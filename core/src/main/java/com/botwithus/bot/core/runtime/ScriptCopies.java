package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.BotScript;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Makes another client's set of the scripts a load pass loaded, without a second pass.
 *
 * <p>A pass deletes the staged copies of the passes before it, which takes a library JAR
 * away from a running script that has not used it yet. This reads the copies the given
 * pass staged and touches nothing else, so scripts on other clients keep theirs.</p>
 *
 * <p>Each set comes from a module layer of its own, defined from what the pass resolved.
 * So two clients share neither a script object nor the static fields of its class, as
 * when each client is given a pass of its own.</p>
 */
public final class ScriptCopies {

    private static final Logger log = LoggerFactory.getLogger(ScriptCopies.class);

    private ScriptCopies() {}

    /**
     * New instances of the scripts in {@code report}, in its order, and of no others. A
     * script whose constructor throws is left out and logged; the rest are still made.
     */
    public static List<BotScript> of(LoadReport report) {
        Map<ModuleLayer, List<BotScript>> byLayer = report.scripts().stream()
                .filter(script -> script.getClass().getModule().getLayer() != null)
                .collect(Collectors.groupingBy(script -> script.getClass().getModule().getLayer(),
                        LinkedHashMap::new, Collectors.toList()));
        List<BotScript> copies = new ArrayList<>();
        byLayer.forEach((layer, loaded) -> copies.addAll(copiesOf(layer, loaded)));
        return copies;
    }

    private static List<BotScript> copiesOf(ModuleLayer layer, List<BotScript> loaded) {
        Set<String> wanted = loaded.stream().map(script -> script.getClass().getName()).collect(Collectors.toSet());
        List<BotScript> copies = new ArrayList<>();
        ClassLoader parent = loaded.getFirst().getClass().getClassLoader().getParent();
        ModuleLayer own = layer.parents().getFirst().defineModulesWithOneLoader(layer.configuration(), parent);
        for (ServiceLoader.Provider<BotScript> provider : providersIn(own)) {
            addCopy(provider, wanted, copies);
        }
        return copies;
    }

    private static List<ServiceLoader.Provider<BotScript>> providersIn(ModuleLayer layer) {
        return ServiceLoader.load(layer, BotScript.class).stream().toList();
    }

    private static void addCopy(ServiceLoader.Provider<BotScript> provider, Set<String> wanted,
                                List<BotScript> copies) {
        try {
            BotScript copy = provider.get();
            if (wanted.contains(copy.getClass().getName())) {
                copies.add(copy);
            }
        } catch (ServiceConfigurationError e) {
            log.warn("Could not make {} again for another client", provider.type().getName(), e);
        }
    }
}
