package com.botwithus.bot.core.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.Spliterator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Creates the scripts of one module layer, so that one that cannot be created costs only
 * itself and not the rest of the folder.
 *
 * <p>Whatever a script's own code throws while it is created is that script's failure, an
 * {@link OutOfMemoryError} or a {@link StackOverflowError} too: by the time it gets here
 * the constructor has been left and what it held is garbage, and giving up would take
 * every other script from every client without ending the process. The same errors thrown
 * by the lookup itself are the host's trouble, not one script's, and are not caught.</p>
 */
final class ScriptProviders {

    private static final Logger log = LoggerFactory.getLogger(ScriptProviders.class);

    private ScriptProviders() {}

    /**
     * @param scripts  one instance of every script that could be created
     * @param failures one for every script of the JAR being loaded that could not
     */
    record Created<S>(List<S> scripts, List<ScriptLoadException> failures) {
    }

    /**
     * What the JDK said of one script.
     *
     * @param message its message, which mostly names the script's class
     * @param why     what went wrong
     */
    private record Problem(String message, Throwable why) {

        static Problem of(ServiceConfigurationError error) {
            return new Problem(error.getMessage(), Optional.ofNullable(error.getCause()).orElse(error));
        }

        /** The class among {@code names} that the message names; the longest, as one name can start another. */
        Optional<String> scriptIn(Set<String> names) {
            return names.stream().filter(message::contains).max(Comparator.comparingInt(String::length));
        }
    }

    /**
     * Creates every script that {@code layer} provides.
     *
     * <p>A JAR with no module descriptor shares its layer with every other such JAR in the
     * folder. Only failures of {@code module}'s own scripts are returned, because each of
     * the others is reported when its own JAR is loaded.</p>
     *
     * @param module the module of the JAR being loaded
     */
    static <S> Created<S> create(ModuleLayer layer, String module, Class<S> service) {
        List<Problem> problems = new ArrayList<>();
        List<ServiceLoader.Provider<S>> providers = lookUp(layer, service, problems);
        List<S> scripts = new ArrayList<>();
        for (ServiceLoader.Provider<S> provider : providers) {
            try {
                scripts.add(provider.get());
            } catch (ServiceConfigurationError e) {
                problems.add(Problem.of(e));
            }
        }
        Set<String> own = declared(layer.findModule(module).stream(), service);
        Set<String> all = declared(layer.modules().stream(), service);
        Set<String> found = providers.stream().map(provider -> provider.type().getName()).collect(Collectors.toSet());
        return new Created<>(scripts, failuresOf(own, all, found, problems));
    }

    /**
     * Finds the providers and adds a problem for each that cannot be used. The JDK moves on
     * to the next provider before it looks at one, so going on after an error ends.
     */
    private static <S> List<ServiceLoader.Provider<S>> lookUp(ModuleLayer layer, Class<S> service,
                                                              List<Problem> problems) {
        List<ServiceLoader.Provider<S>> providers = new ArrayList<>();
        Spliterator<ServiceLoader.Provider<S>> lookup = ServiceLoader.load(layer, service).stream().spliterator();
        boolean hasMore = true;
        while (hasMore) {
            try {
                hasMore = lookup.tryAdvance(providers::add);
            } catch (ServiceConfigurationError e) {
                problems.add(Problem.of(e));
            } catch (LinkageError e) {
                // A class that a constructor of the script names is missing; the JDK lets it through.
                problems.add(new Problem("", e));
            }
        }
        return providers;
    }

    /** The script classes {@code modules} say they provide. */
    private static Set<String> declared(Stream<Module> modules, Class<?> service) {
        return modules.flatMap(module -> module.getDescriptor().provides().stream())
                .filter(provides -> provides.service().equals(service.getName()))
                .flatMap(provides -> provides.providers().stream())
                .collect(Collectors.toSet());
    }

    /**
     * The problems with the scripts {@code own}, out of {@code all} of the layer's. Some
     * lookup errors do not name the script; those are about the scripts that were neither
     * {@code found} nor named by another problem.
     */
    private static List<ScriptLoadException> failuresOf(Set<String> own, Set<String> all, Set<String> found,
                                                        List<Problem> problems) {
        Set<String> named = problems.stream().flatMap(problem -> problem.scriptIn(all).stream())
                .collect(Collectors.toSet());
        String unnamed = own.stream().filter(name -> !found.contains(name) && !named.contains(name))
                .sorted().collect(Collectors.joining(" or "));

        List<ScriptLoadException> failures = new ArrayList<>();
        for (Problem problem : problems) {
            String script = problem.scriptIn(all).map(name -> own.contains(name) ? name : "").orElse(unnamed);
            if (script.isEmpty()) {
                log.debug("A script of another JAR could not be created: {}", problem.message());
            } else {
                failures.add(new ScriptLoadException(script, ScriptErrorCopy.of(problem.why())));
            }
        }
        return failures;
    }
}
