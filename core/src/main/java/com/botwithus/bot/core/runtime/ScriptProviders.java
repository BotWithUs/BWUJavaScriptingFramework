package com.botwithus.bot.core.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.annotation.AnnotationFormatError;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.Spliterator;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Creates the scripts of one module layer, so that one that cannot be created costs only
 * itself and not the rest of the folder.
 *
 * <p>Whatever a script's own code throws while it is created is that script's failure, an
 * {@link OutOfMemoryError} or a {@link StackOverflowError} too: by the time it gets here
 * the constructor has been left, and giving up would take every other script from every
 * client without ending the process. The same errors thrown by the lookup itself are the
 * host's trouble, not one script's, and are not caught.</p>
 */
final class ScriptProviders {

    private static final Logger log = LoggerFactory.getLogger(ScriptProviders.class);

    private ScriptProviders() {}

    /**
     * @param scripts  one instance of every script that could be loaded
     * @param failures one for every script of the JAR being loaded that could not
     */
    record Created<S>(List<S> scripts, List<ScriptLoadException> failures) {
    }

    /**
     * What went wrong with one script.
     *
     * @param place   how many providers the JDK had looked at before this one
     * @param message text that mostly names the script's class
     * @param why     what went wrong
     */
    private record Problem(int place, String message, Throwable why) {

        static Problem of(int place, ServiceConfigurationError error) {
            return new Problem(place, error.getMessage(), Optional.ofNullable(error.getCause()).orElse(error));
        }

        /** Whether the message has {@code script} in it as a whole name, and not as part of a longer one. */
        boolean names(String script) {
            return Pattern.compile("(?<![\\w$.])" + Pattern.quote(script) + "(?![\\w$])").matcher(message).find();
        }
    }

    /**
     * What the JDK gave for the scripts of a layer.
     *
     * @param scripts  the ones that could be loaded
     * @param found    the classes of the ones it could look up
     * @param problems one for each of the others
     */
    private record Attempts<S>(List<S> scripts, Set<String> found, List<Problem> problems) {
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
        Attempts<S> attempts = attemptAll(layer, service);
        List<String> own = declared(layer.findModule(module).stream(), service);
        List<String> all = declared(layer.modules().stream(), service);
        return new Created<>(attempts.scripts(), failuresOf(own, all, attempts));
    }

    /**
     * Looks up and creates the scripts one by one. The JDK moves on to the next provider
     * before it looks at one, so going on after an error ends.
     */
    private static <S> Attempts<S> attemptAll(ModuleLayer layer, Class<S> service) {
        Attempts<S> attempts = new Attempts<>(new ArrayList<>(), new HashSet<>(), new ArrayList<>());
        Spliterator<ServiceLoader.Provider<S>> lookup = ServiceLoader.load(layer, service).stream().spliterator();
        boolean hasMore = true;
        for (int place = 0; hasMore; place++) {
            int current = place;
            try {
                hasMore = lookup.tryAdvance(provider -> attempt(provider, current, attempts));
            } catch (ServiceConfigurationError e) {
                attempts.problems().add(Problem.of(place, e));
            } catch (LinkageError | SecurityException e) {
                // A class that a constructor of the script names is missing, or the script's own
                // does not match its signature; the JDK lets both through.
                attempts.problems().add(new Problem(place, "", e));
            }
        }
        return attempts;
    }

    private static <S> void attempt(ServiceLoader.Provider<S> provider, int place, Attempts<S> attempts) {
        String type = provider.type().getName();
        attempts.found().add(type);
        try {
            S script = provider.get();
            // Every runtime asks for the name when it registers the script, and one that throws would stop it there.
            JarLoadOutcome.nameOf(script);
            attempts.scripts().add(script);
        } catch (ServiceConfigurationError e) {
            attempts.problems().add(Problem.of(place, e));
        } catch (RuntimeException | LinkageError | AnnotationFormatError e) {
            attempts.problems().add(new Problem(place, type, e));
        }
    }

    /** The script classes {@code modules} say they provide, each module's in the order the JDK looks at them. */
    private static List<String> declared(Stream<Module> modules, Class<?> service) {
        return modules.flatMap(module -> module.getDescriptor().provides().stream())
                .filter(provides -> provides.service().equals(service.getName()))
                .flatMap(provides -> provides.providers().stream())
                .toList();
    }

    /** The problems with the scripts {@code own}, out of {@code all} of the layer's. */
    private static List<ScriptLoadException> failuresOf(List<String> own, List<String> all, Attempts<?> attempts) {
        boolean isAlone = own.size() == all.size();
        List<ScriptLoadException> failures = new ArrayList<>();
        for (Problem problem : attempts.problems()) {
            String script = isAlone && problem.place() < own.size()
                    ? own.get(problem.place()) : scriptByMessage(problem, own, all, attempts);
            if (script.isEmpty()) {
                log.debug("A script of another JAR could not be loaded: {}", problem.message());
            } else {
                failures.add(new ScriptLoadException(script, ScriptErrorCopy.of(problem.why())));
            }
        }
        return failures;
    }

    /**
     * The script of {@code own} that {@code problem} is about when the layer has other
     * JARs' scripts too, whose order is not defined; empty when it is about one of those.
     * Some lookup errors name no script: those are about the scripts that were neither
     * found nor named by another problem. Where several fit, all of them are named.
     */
    private static String scriptByMessage(Problem problem, List<String> own, List<String> all,
                                          Attempts<?> attempts) {
        if (all.stream().anyMatch(problem::names)) {
            return either(own, problem::names);
        }
        return either(own, script -> !attempts.found().contains(script)
                && attempts.problems().stream().noneMatch(other -> other.names(script)));
    }

    private static String either(List<String> scripts, Predicate<String> fits) {
        return scripts.stream().filter(fits).sorted().collect(Collectors.joining(" or "));
    }
}
