package com.botwithus.bot.core.runtime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Script JARs with a script that cannot be loaded, compiled at test time. */
final class BadScripts {

    /** What is wrong with a script, and what a failed load must say about it. */
    enum Fault {
        NONE("", ""),
        CONSTRUCTOR_THROWS("public %s() { throw new IllegalStateException(\"no config\"); }",
                "IllegalStateException: no config"),
        CONSTRUCTOR_THROWS_AN_ERROR("public %s() { throw new AssertionError(\"not now\"); }",
                "AssertionError: not now"),
        CONSTRUCTOR_NEVER_ENDS_ITS_CALLS("public %1$s() { new %1$s(); }", "StackOverflowError"),
        CONSTRUCTOR_ASKS_FOR_TOO_MUCH_MEMORY(
                "public long[][] all; public %s() { all = new long[Integer.MAX_VALUE][]; }", "OutOfMemoryError"),
        STATIC_INITIALISER_THROWS("static final int SOUPS = Integer.parseInt(\"soup\");",
                "NumberFormatException: For input string: \"soup\""),
        CONSTRUCTOR_USES_A_MISSING_CLASS("public %s() { new gone.Gone(); }", "NoClassDefFoundError: gone/Gone"),
        CONSTRUCTOR_THROWS_WHAT_CANNOT_BE_READ("""
                static class Sour extends RuntimeException {
                    public String getMessage() { throw new IllegalStateException("no message"); }
                }
                public %s() { throw new Sour(); }
                """, "Bad$Sour"),
        A_METHOD_HAS_A_MISSING_TYPE("public gone.Gone method() { return null; }", "NoClassDefFoundError: gone/Gone"),
        A_CONSTRUCTOR_HAS_A_MISSING_TYPE("public %1$s() { } public %1$s(gone.Gone gone) { }",
                "NoClassDefFoundError: gone/Gone"),
        CLASS_IS_NOT_IN_THE_JAR("", "not found"),
        CONSTRUCTOR_THROWS_WITH_CAUSES("""
                public %s() {
                    throw new IllegalStateException("could not start", new IllegalArgumentException("bad settings",
                            new java.io.FileNotFoundException("settings.json")));
                }
                """, "IllegalStateException: could not start"),
        MESSAGE_STARTS_WITH_A_NEW_LINE("public %s() { throw new IllegalStateException(\"\\n  no config\"); }",
                "could not be loaded: java.lang.IllegalStateException: no config"),
        READING_THE_MESSAGE_THROWS_A_CHECKED_EXCEPTION("""
                static class Sour extends RuntimeException {
                    @SuppressWarnings("unchecked")
                    static <T extends Throwable> void sneak(Throwable thrown) throws T { throw (T) thrown; }
                    public String getMessage() {
                        Sour.<RuntimeException>sneak(new java.io.IOException("sneaked"));
                        return null;
                    }
                }
                public %s() { throw new Sour(); }
                """, "Bad$Sour"),
        /** The script is a class inside {@code <Name>}, and only that outer class is missing. */
        OUTER_CLASS_IS_NOT_IN_THE_JAR("""
                public static class Inner implements %2$s {
                    public void onStart(%3$s context) { }
                    public int onLoop() { return -1; }
                    public void onStop() { }
                }
                """, "NoClassDefFoundError: bad/Bad"),
        /** Built against an annotation that has no name; only without a module descriptor. */
        MANIFEST_HAS_NO_NAME("", "IncompleteAnnotationException"),
        /** Not a fault: notes in a system property that it was created. */
        NONE_BUT_COUNTED("public %s() { System.setProperty(\"" + MADE_KEY + "\","
                + " System.getProperty(\"" + MADE_KEY + "\", \"\") + \"%1$s \"); }", ""),
        /** Not a fault: the JDK creates it through this method, in a named module. */
        NONE_BUT_MADE_BY_A_METHOD("public static %2$s provider() { return new %1$s(); }", ""),
        /** Made by a method that says it returns {@code Main}, another script of the package. */
        METHOD_FOR_MAIN_THROWS("public static Main provider() { throw new IllegalStateException(\"no main\"); }",
                "IllegalStateException: no main");

        private static final Set<Fault> NOT_FAULTS = EnumSet.of(NONE, NONE_BUT_COUNTED, NONE_BUT_MADE_BY_A_METHOD,
                METHOD_FOR_MAIN_THROWS);
        private static final Set<Fault> ONLY_IN_NAMED_MODULES = EnumSet.of(A_METHOD_HAS_A_MISSING_TYPE);
        private static final Set<Fault> ONLY_WITHOUT_DESCRIPTOR = EnumSet.of(MANIFEST_HAS_NO_NAME);

        private final String members;
        private final String reason;

        Fault(String members, String reason) {
            this.members = members;
            this.reason = reason;
        }

        /** The faults that stop a script of a named module, or else of a JAR with no descriptor. */
        static List<Fault> ofScripts(boolean isNamedModule) {
            Set<Fault> others = isNamedModule ? ONLY_WITHOUT_DESCRIPTOR : ONLY_IN_NAMED_MODULES;
            return Arrays.stream(values()).filter(f -> !NOT_FAULTS.contains(f) && !others.contains(f)).toList();
        }

        /** Text that says why the script could not be loaded. */
        String reason() {
            return reason;
        }
    }

    /** A script class, {@code <package>.<Name>}, and its fault. */
    record Script(String className, Fault fault) {

        String packageName() {
            return className.substring(0, className.lastIndexOf('.'));
        }

        String simpleName() {
            return className.substring(className.lastIndexOf('.') + 1);
        }

        String path(String extension) {
            return className.replace('.', '/') + extension;
        }

        /** The class the JAR provides, as source code names it. */
        String provided() {
            return fault == Fault.OUTER_CLASS_IS_NOT_IN_THE_JAR ? className + ".Inner" : className;
        }

        boolean isClassDeleted() {
            return fault == Fault.CLASS_IS_NOT_IN_THE_JAR || fault == Fault.OUTER_CLASS_IS_NOT_IN_THE_JAR;
        }

        String annotation() {
            return fault == Fault.MANIFEST_HAS_NO_NAME ? "@com.botwithus.bot.api.ScriptManifest" : "";
        }
    }

    /** The system property {@link Fault#NONE_BUT_COUNTED} scripts add their names to. */
    static final String MADE_KEY = "bad.scripts.made";

    private static final Path MANIFEST_ANNOTATION = Path.of("com", "botwithus", "bot", "api", "ScriptManifest");
    private static final String API_MODULE = "com.botwithus.bot.api";
    private static final String MISSING_PACKAGE = "gone";
    private static final String SOURCE = """
            package %s;
            %s public class %s implements %s {
                %s
                public void onStart(%s context) { }
                public int onLoop() { return -1; }
                public void onStop() { }
            }
            """;

    private static final String NAMELESS_MANIFEST = """
            package com.botwithus.bot.api;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            public @interface ScriptManifest { }
            """;

    private final ScriptKind kind;
    private final Path work;
    private final List<String> modulePath;

    private BadScripts(ScriptKind kind, Path work, List<String> modulePath) {
        this.kind = kind;
        this.work = work;
        this.modulePath = modulePath;
    }

    /** JARs with no module descriptor, whose scripts are named by {@code META-INF/services}. */
    static BadScripts withoutDescriptor(ScriptKind kind, Path work) {
        return new BadScripts(kind, work, List.of());
    }

    /** JARs with a module descriptor that provides their scripts, compiled against {@code modulePath}. */
    static BadScripts withDescriptor(ScriptKind kind, Path work, String modulePath) {
        return new BadScripts(kind, work, List.of("--module-path", modulePath));
    }

    /** Writes {@code jar} with {@code scripts}, which it provides in this order. They share one package. */
    void write(Path jar, Script... scripts) throws IOException {
        Path root = Files.createTempDirectory(Files.createDirectories(work), "jar");
        Path src = root.resolve("src");
        Path classes = Files.createDirectories(root.resolve("classes"));
        String pkg = scripts[0].packageName();
        source(src.resolve(MISSING_PACKAGE).resolve("Gone.java"), "package gone; public class Gone { }");
        source(src.resolve(pkg).resolve("Filler.java"), "package " + pkg + "; class Filler { }");
        for (Script script : scripts) {
            source(src.resolve(script.path(".java")), SOURCE.formatted(pkg, script.annotation(), script.simpleName(),
                    kind.service(), script.fault().members.formatted(script.simpleName(), kind.service(), kind.context()),
                    kind.context()));
            if (script.fault() == Fault.MANIFEST_HAS_NO_NAME) {
                source(src.resolve(MANIFEST_ANNOTATION + ".java"), NAMELESS_MANIFEST);
            }
        }
        String names = Arrays.stream(scripts).map(Script::provided).collect(Collectors.joining(", "));
        if (modulePath.isEmpty()) {
            source(classes.resolve("META-INF").resolve("services").resolve(kind.service()),
                    names.replace(", ", "\n").replace(".Inner", "$Inner"));
        } else {
            source(src.resolve("module-info.java"), "module " + pkg + " { requires " + API_MODULE
                    + "; provides " + kind.service() + " with " + names + "; }");
        }
        compile(src, classes);
        Files.delete(classes.resolve(MISSING_PACKAGE).resolve("Gone.class"));
        Files.deleteIfExists(classes.resolve(MANIFEST_ANNOTATION + ".class"));
        for (Script script : scripts) {
            if (script.isClassDeleted()) {
                Files.delete(classes.resolve(script.path(".class")));
            }
        }
        TestModules.jar(jar, classes);
    }

    private static void source(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private void compile(Path src, Path classes) throws IOException {
        List<String> args = new ArrayList<>(List.of("-proc:none", "-d", classes.toString()));
        args.addAll(modulePath.isEmpty()
                ? List.of("--class-path", System.getProperty("java.class.path")) : modulePath);
        try (Stream<Path> files = Files.walk(src)) {
            files.filter(Files::isRegularFile).map(Path::toString).forEach(args::add);
        }
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(said, true, StandardCharsets.UTF_8)) {
            int status = ToolProvider.getSystemJavaCompiler().run(null, out, out, args.toArray(String[]::new));
            assertEquals(0, status, () -> "the script must compile: " + said.toString(StandardCharsets.UTF_8));
        }
    }
}
