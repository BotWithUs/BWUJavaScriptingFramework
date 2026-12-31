package com.botwithus.bot.core.sdn;

import com.botwithus.bot.api.BotScript;
import com.botwithus.bot.core.runtime.BoundedConstruction;
import com.botwithus.bot.core.runtime.SDNScriptLoader;
import com.botwithus.bot.core.runtime.SdnDelivery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The Store scripts this host has been delivered since it started, held so every
 * client can have them, not just the clients connected at the moment of delivery.
 *
 * <p>A delivered jar is defined once, in memory, and never becomes a file. This
 * keeps a factory for each script it provided, so a client that connects later
 * and a reload of {@code scripts/} both get the script back without asking the
 * launcher again, and each client gets its own instance: a script object holds
 * per-run state, so one instance shared by two clients would share it.
 *
 * <p>Nothing here is persisted. What survives a restart is the
 * {@link InstalledScriptsLedger}'s record of which catalogue ids were installed;
 * {@link StoreRestorer} asks the launcher for those again. One shelf per host,
 * owned by the composition root; thread-safe.
 */
public final class StoreShelf {

    private static final Logger log = LoggerFactory.getLogger(StoreShelf.class);

    /**
     * One delivered script.
     *
     * @param catalogueId the catalogue entry it was delivered for; empty when the
     *                    delivery could not be paired with its request
     * @param type        its class, which every delivery defines anew
     * @param factory     makes a new instance of it
     */
    private record Copy(Optional<String> catalogueId, Class<?> type, Supplier<BotScript> factory) {}

    private final Object lock = new Object();
    /** Keyed by script class, in delivery order. Guarded by {@link #lock}. */
    private final Map<String, Copy> byClass = new LinkedHashMap<>();
    /** Classes a copy of which overran its budget this run. Guarded by {@link #lock}. */
    private final Set<String> stalledCopies = new HashSet<>();
    /** Which of {@link #stalledCopies} have been warned about. Guarded by {@link #lock}. */
    private final Set<String> warnedStalled = new HashSet<>();

    /** How long one new instance may take to construct. */
    private final Duration budget;

    /** An empty shelf; the host builds one and shares it. */
    public StoreShelf() {
        this(SDNScriptLoader.CONSTRUCT_BUDGET);
    }

    /** As {@link #StoreShelf()}, with the budget for each new instance; for tests. */
    public StoreShelf(Duration budget) {
        this.budget = budget;
    }

    /**
     * Shelves the scripts in {@code jar}, delivered for {@code catalogueId},
     * replacing any earlier delivery of the same class.
     *
     * @return the class names shelved
     */
    public List<String> stock(Optional<String> catalogueId, SdnDelivery.Jar jar) {
        List<String> classes = new ArrayList<>();
        synchronized (lock) {
            for (int i = 0; i < jar.scripts().size(); i++) {
                Class<?> type = jar.scripts().get(i).getClass();
                String cls = type.getName();
                byClass.put(cls, new Copy(catalogueId, type, jar.copies().get(i)));
                // A new delivery is a new loader: its instances get a fresh chance.
                stalledCopies.remove(cls);
                warnedStalled.remove(cls);
                classes.add(cls);
            }
        }
        return classes;
    }

    /** A new instance of every shelved script, in delivery order. */
    public List<BotScript> freshCopies() {
        return freshCopiesOf(classes());
    }

    /**
     * A new instance of each shelved script whose class {@code isKnown} does not accept,
     * skipping as {@link #freshCopiesOf} does. Makes nothing when it accepts them all.
     */
    public List<BotScript> freshCopiesExcept(Predicate<Class<?>> isKnown) {
        List<Map.Entry<String, Copy>> shelved;
        synchronized (lock) {
            shelved = byClass.entrySet().stream().map(e -> Map.entry(e.getKey(), e.getValue())).toList();
        }
        // Outside the lock: the caller's test may take a lock of its own.
        return copiesOf(shelved.stream().filter(e -> !isKnown.test(e.getValue().type())).toList());
    }

    /**
     * A new instance of each shelved script whose class is in {@code classes}. A
     * class not on the shelf is skipped, and so is one whose constructor throws,
     * which costs that script on this client and nothing else.
     */
    public List<BotScript> freshCopiesOf(Collection<String> classes) {
        List<Map.Entry<String, Copy>> wanted;
        synchronized (lock) {
            wanted = byClass.entrySet().stream().filter(e -> classes.contains(e.getKey()))
                    .map(e -> Map.entry(e.getKey(), e.getValue())).toList();
        }
        return copiesOf(wanted);
    }

    private List<BotScript> copiesOf(List<Map.Entry<String, Copy>> wanted) {
        List<BotScript> copies = new ArrayList<>();
        for (Map.Entry<String, Copy> e : wanted) {
            if (Thread.currentThread().isInterrupted()) {
                log.info("SDN: interrupted; not making the remaining {} Store script instance(s)",
                        wanted.size() - copies.size());
                break;
            }
            if (isStalled(e.getKey())) {
                continue;
            }
            copyOf(e.getKey(), e.getValue()).ifPresent(copies::add);
        }
        return copies;
    }

    /**
     * Whether a copy of {@code cls} already overran its budget. Its thread is still
     * running and holds the class, so another attempt would cost another budget and
     * another thread for the same answer; it is skipped, with one WARN the first time.
     */
    private boolean isStalled(String cls) {
        synchronized (lock) {
            if (!stalledCopies.contains(cls)) {
                return false;
            }
            if (warnedStalled.add(cls)) {
                log.warn("SDN: not making new instances of Store script {} this run: an earlier one did not "
                        + "finish constructing", cls);
            }
            return true;
        }
    }

    /**
     * One new instance, made within the same budget as the first, so a constructor
     * that blocks costs that script on this client rather than the connect or reload
     * that asked for it.
     */
    private Optional<BotScript> copyOf(String cls, Copy copy) {
        return switch (BoundedConstruction.construct(cls, copy.factory(), budget)) {
            case BoundedConstruction.Outcome.Built<BotScript> built -> Optional.of(built.instance());
            case BoundedConstruction.Outcome.Threw<BotScript> threw -> {
                log.warn("SDN: could not make a new instance of Store script {}: {}", cls, threw.error().toString());
                yield Optional.empty();
            }
            case BoundedConstruction.Outcome.TimedOut<BotScript> timedOut -> {
                log.error("SDN: a new instance of Store script {} did not finish constructing within {} s; "
                        + "making no more instances of it this run. Where it was stuck:{}",
                        cls, timedOut.budget().toSeconds(), timedOut.stackDump());
                synchronized (lock) {
                    stalledCopies.add(cls);
                }
                yield Optional.empty();
            }
            case BoundedConstruction.Outcome.Interrupted<BotScript> ignored -> {
                log.info("SDN: interrupted while making a new instance of Store script {}", cls);
                yield Optional.empty();
            }
        };
    }

    /** The class names on the shelf. */
    public Set<String> classes() {
        synchronized (lock) {
            return Set.copyOf(byClass.keySet());
        }
    }

    /** The catalogue ids at least one shelved script was delivered for. */
    public Set<String> catalogueIds() {
        synchronized (lock) {
            return byClass.values().stream().flatMap(c -> c.catalogueId().stream()).collect(Collectors.toSet());
        }
    }
}
