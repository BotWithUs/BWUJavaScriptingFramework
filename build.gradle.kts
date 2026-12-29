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
// property asks for them. Asking must never end in a green run that tested nothing
// or tested the wrong file, so a build with a Test task stops when an option on its
// command line:
//   - is blank, or is on/off and anything but `true` or `false` (the tests skip on it);
//   - does not reach the test JVM. Gradle does not pass its own -D flags on, so a
//     task that neither sets nor forwards the property would skip the test;
//   - names a file that is not there. The host then falls back to the installed one.
// This looks at the task graph, not in a doFirst, so an up-to-date or cached test
// task is caught as well.
val optInPrefixes = listOf("botwithus.smoke.", "botwithus.live.")
val otherOptIns = listOf("botwithus.varp.lobby", "botwithus.gameval.build.live",
        "worldwalker.testArtifact", "worldwalker.f2pArtifact")
// The opt-ins that carry a value. Any other is on/off, so a new one is held to that.
val valueOptIns = setOf("botwithus.live.account", "botwithus.live.cacheHoldMs",
        "botwithus.live.dropItemId", "botwithus.live.expectOpenIfaces",
        "botwithus.live.expectOpenIfaceTypes", "botwithus.live.groundItemId",
        "botwithus.live.protectedAccount", "botwithus.live.serviceExe",
        "worldwalker.testArtifact", "worldwalker.f2pArtifact")
val teleportsFolder = "worldwalker.teleports"
val pathOptions = listOf("nxtcache.dll", "botwithus.gameval", "worldwalker.dll", "worldwalker.artifact",
        "worldwalker.testArtifact", "worldwalker.f2pArtifact", teleportsFolder)

// Read while configuring, not in whenReady: a configuration cache hit skips whenReady,
// and only options read here make a changed command line miss the cache.
fun systemOptions(names: List<String>) =
    names.mapNotNull { name -> providers.systemProperty(name).orNull?.let { name to it } }.toMap()
val optIns = optInPrefixes.map { providers.systemPropertiesPrefixedBy(it).get() }
    .fold(systemOptions(otherOptIns)) { all, some -> all + some }.toSortedMap()
val systemPaths = systemOptions(pathOptions)
val projectPaths = gradle.startParameter.projectProperties.filterKeys { it in pathOptions }

fun requireUsableValue(property: String, value: String) {
    val isOnOff = property !in valueOptIns
    if (value.isBlank() || (isOnOff && value != "true" && value != "false")) {
        throw GradleException("-D$property=$value would skip what it asks for. " +
                if (isOnOff) "Set it to exactly true or false." else "Give it a value.")
    }
}

fun requireForwarded(property: String, scheduled: List<Test>) {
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

// Only a task that takes this very value counts, so a path from local.properties, a
// developer's default, is left alone. The test JVM resolves a relative path against
// its own working directory, which is the module's and not the root.
fun requirePath(flag: String, property: String, value: String, scheduled: List<Test>) {
    scheduled.filter { it.systemProperties[property] == value }.forEach { task ->
        val path = task.workingDir.resolve(value)
        val isThere = if (property == teleportsFolder) path.isDirectory else path.isFile
        if (value.isBlank() || !isThere) {
            throw GradleException("$flag$property=$value: ${task.path} finds nothing at $path, so it " +
                    "would not test what you named. Give an absolute path that exists.")
        }
    }
}

gradle.taskGraph.whenReady {
    val scheduled = allTasks.filterIsInstance<Test>()
    if (scheduled.isNotEmpty()) {
        optIns.forEach { (property, value) -> requireUsableValue(property, value) }
        optIns.filterValues { it != "false" }.keys.forEach { requireForwarded(it, scheduled) }
        systemPaths.forEach { (property, value) -> requirePath("-D", property, value, scheduled) }
        projectPaths.forEach { (property, value) -> requirePath("-P", property, value, scheduled) }
    }
}

tasks.register<CreateScript>("createScript")
