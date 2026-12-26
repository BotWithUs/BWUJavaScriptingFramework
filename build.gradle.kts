import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    alias(libs.plugins.beryx.jlink) apply false
}

// Release builds pass `-PreleaseVersion=<x.y.z>`; the publish workflow derives
// it from the git tag with the leading `v` stripped. Local builds and CI test
// runs stay on the snapshot version, which is never published.
val projectVersion = providers.gradleProperty("releaseVersion").getOrElse("1.0-SNAPSHOT")

group = "com.botwithus"
version = projectVersion

subprojects {
    apply(plugin = "java")

    group = "com.botwithus"
    version = projectVersion

    configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
        modularity.inferModulePath = true
    }

    repositories {
        mavenCentral()
        // com.botwithus:msgpack is published to the project's own static Maven
        // repository (GitHub Pages), not to Maven Central.
        maven { url = uri("https://botwithus.github.io/maven") }
    }

    // Type-safe `libs.*` accessors are not generated inside the root
    // `subprojects { ... }` block, so look the catalog up by name and
    // resolve aliases through `findLibrary` / `findBundle`.
    val libs = rootProject.extensions
        .getByType(VersionCatalogsExtension::class.java)
        .named("libs")

    dependencies {
        "testImplementation"(platform(libs.findLibrary("junit-bom").get()))
        "testImplementation"(libs.findLibrary("junit-jupiter").get())
        "testImplementation"(libs.findBundle("mockito").get())
        "testRuntimeOnly"(libs.findLibrary("junit-platform-launcher").get())
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        // Stamps the build's version into each module descriptor, which is where
        // a script run log's `host_version` header reads it from (HostIdentity).
        // Without it every run log said `unknown`.
        options.javaModuleVersion = projectVersion
        // -Werror is on. The three suppressed lints below are deliberate:
        //   -restricted        — Panama (java.lang.foreign) is the SUPPORTED
        //                        alternative to JNI per the project's rules;
        //                        every native call to bwu / NXTCache / worldwalker
        //                        is intentionally a restricted method.
        //   -this-escape       — flagged on UI / native bridge constructors that
        //                        publish `this` for callbacks (ImGui Application
        //                        subclasses, downcall handle binding). Fixing is
        //                        a constructor redesign, not a lint sweep.
        //   -requires-automatic — module-info entries for automatic-module
        //                        dependencies; addressed by
        //                        extra-java-module-info shims where available.
        options.compilerArgs.addAll(
            listOf(
                "-Xlint:all,-restricted,-this-escape,-requires-automatic,-requires-transitive-automatic,-text-blocks",
                "-Werror",
                "-parameters",
            )
        )
    }

    tasks.named<Test>("test") {
        useJUnitPlatform()
    }
}

// Tests that need a live game, launcher or native artifact are off until a system
// property asks for them. Gradle does not pass its own -D flags on to the test JVM,
// so a task that neither sets nor forwards the property would skip the test and
// still pass. Stop instead, and name the tasks that take it. This looks at the task
// graph, not in a doFirst, so an up-to-date or cached test task is caught as well.
val optInPrefixes = listOf("botwithus.smoke.", "botwithus.live.")
val optInProperties = setOf("botwithus.varp.lobby", "botwithus.gameval.build.live",
        "worldwalker.testArtifact", "worldwalker.f2pArtifact")
gradle.taskGraph.whenReady {
    val requested = System.getProperties().stringPropertyNames().sorted()
        .filter { name -> name in optInProperties || optInPrefixes.any(name::startsWith) }
        .filter { System.getProperty(it) != "false" }
    val scheduled = allTasks.filterIsInstance<Test>()
    requested.forEach { property ->
        val dropping = scheduled.filter { property !in it.systemProperties }
        if (dropping.isNotEmpty()) {
            val taking = subprojects.flatMap { it.tasks.withType<Test>() }
                .filter { property in it.systemProperties }.map { it.path }
            throw GradleException("-D$property was set, but ${dropping.joinToString { it.path }} " +
                    "would ignore it and skip the tests it asks for. " +
                    if (taking.isEmpty()) "No test task takes this property; check its name."
                    else "Run it on its own with: ${taking.joinToString(" or ")}.")
        }
    }
}

tasks.register<CreateScript>("createScript")
