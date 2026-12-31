plugins {
    alias(libs.plugins.gradlex.extra.java.module.info)
}

dependencies {
    implementation(project(":api"))
    // quest-core is not referenced by core's code. It is pulled onto the
    // runtime module path (and required in module-info) purely so that it
    // becomes a member of the boot ModuleLayer's configuration — the same
    // configuration LocalScriptLoader resolves each script's child layer
    // against. Quest scripts declare `requires com.botwithus.bot.quest`, so
    // without this the child-layer resolve throws FindException. This mirrors
    // how `api` reaches the boot layer for scripts to consume.
    implementation(project(":quest-core"))
    // Pulls skilling-core (+ its sqlite-jdbc/gson) onto the runtime module path
    // so it joins the boot ModuleLayer — see the matching requires in module-info.
    implementation(project(":skilling-core"))
    implementation(libs.msgpack)
    implementation(libs.gson)
    implementation(libs.logback.classic)
    // Reader for the baked gameval name index (~/.botwithus/native/gameval.sqlite).
    // skilling-core already ships this at runtime via its own `implementation`,
    // but core now compiles against it directly, so declare it here too.
    implementation(libs.sqlite.jdbc)
}

extraJavaModuleInfo {
    // No entry for sqlite-jdbc: since 3.47 it ships a real module-info
    // (`org.xerial.sqlitejdbc`), so it needs no patching and jlink can link it
    // directly. Adding one fails the transform with "patching of real modules
    // must be explicitly enabled".
}

// Every live test picks its client through the test helper core.test.LiveAgent,
// which reads botwithus.harness.pid. Forward it to every Test task, not just
// harnessTest: a pid that never reaches the test JVM silently turns a pinned
// run into "whichever single agent is visible", which is the bug the pin
// exists to prevent. LiveAgentTest.harnessPid_reachesTheTestJvm runs only
// when it arrives, so seeing that test pass rather than skip is the proof.
val HARNESS_PID_PROPERTY = "botwithus.harness.pid"
val LIVE_AGENT_PIN_TEST = "liveAgentPinTest"
tasks.withType<Test>().configureEach {
    if (name != LIVE_AGENT_PIN_TEST) {
        System.getProperty(HARNESS_PID_PROPERTY)?.let { systemProperty(HARNESS_PID_PROPERTY, it) }
    }
}

// LiveAgentTest again, pinned to a pid no process can have: odd, so never a
// Windows pid (those are multiples of 4). Under that pin the real environment
// must refuse on any machine, which is the only way the gated
// harnessPid_reachesTheTestJvm and the refusal entry-point test run in every
// build rather than only in a harness run. It reads pipe names and opens none.
// Part of `check`, so CI runs it.
val IMPOSSIBLE_PID = "4294967291"
val liveAgentPinTest = tasks.register<Test>(LIVE_AGENT_PIN_TEST) {
    description = "LiveAgentTest with an impossible pinned pid (no client needed, opens no pipe)"
    group = "verification"
    useJUnitPlatform()
    systemProperty(HARNESS_PID_PROPERTY, IMPOSSIBLE_PID)
    // The marker LiveAgentTest.pinTask_receivesThePinItPromised checks the pin against,
    // so a pin that stops arriving fails this task instead of quietly skipping.
    systemProperty("botwithus.test.expectedPin", IMPOSSIBLE_PID)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.test.LiveAgentTest")
    }
}
tasks.named("check") {
    dependsOn(liveAgentPinTest)
}

tasks.named<Test>("test") {
    // GamevalIndexLiveTest skips cleanly (JUnit Assumptions) when no
    // gameval.sqlite is present, and otherwise picks up the one in
    // ~/.botwithus/native/. Forward the dev override so it can be pointed
    // elsewhere:
    //   ./gradlew :core:test -Dbotwithus.gameval=<path>\gameval.sqlite
    System.getProperty("botwithus.gameval")?.let { systemProperty("botwithus.gameval", it) }
    // The NXTCache live tests load the NXTCache.dll this names, else the deployed one.
    // Only the DLL is forwarded, not the cache source, so discovery still runs:
    //   ./gradlew :core:test -Dnxtcache.dll=<path to NXTCache.dll>
    System.getProperty("nxtcache.dll")?.let { systemProperty("nxtcache.dll", it) }
    // Gradle sees the path, not the file: one rebuilt in place must be tested again.
    val namesAFile = listOf("botwithus.gameval", "nxtcache.dll").any { it in systemProperties }
    outputs.upToDateWhen { !namesAFile }
    // sqlite-jdbc System.load()s its native lib when the gameval tests open an
    // index; without this the JVM prints a restricted-method warning per fork.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // The launcher protocol's opt-in checks (tasks below) need a launcher
    // checkout or Windows; they never run here, so they never count as skipped.
    filter {
        excludeTestsMatching(LAUNCHER_DRIFT_TEST)
        excludeTestsMatching(LAUNCHER_SCOPE_LIVE_TEST)
        excludeTestsMatching(GAMEVAL_LOCAL_BUILD_LIVE_TEST)
        excludeTestsMatching(PRODUCER_HEADER_DRIFT_TEST)
    }
}

// ScriptModuleBoundaryTest starts a host of its own: a JVM with this module's jar
// and its runtime dependencies on the module path, as the shipped image has them,
// with the test's driver patched into this module. The test JVM itself runs on
// the class path, where no module boundary exists to check. These are inputs, so
// a changed descriptor reruns the test; nothing here reaches a runtime launch path.
tasks.named<Test>("test") {
    val boundaryHostJar = tasks.jar.flatMap { it.archiveFile }
    val boundaryHostDeps = configurations.runtimeClasspath
    val boundaryHostPatch = sourceSets.test.get().output.classesDirs
    inputs.files(boundaryHostJar).withPropertyName("boundaryHostJar")
    inputs.files(boundaryHostDeps).withPropertyName("boundaryHostDeps")
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-Dbotwithus.test.hostJar=${boundaryHostJar.get().asFile.absolutePath}",
            "-Dbotwithus.test.hostModulePath=${boundaryHostDeps.get().asPath}",
            "-Dbotwithus.test.hostPatch=${boundaryHostPatch.asPath}",
        )
    })
}

// HostMakesNoHttpRequestsTest reads the api jar as well as the host jar (above),
// so a compiled reference to an HTTP client in either fails it. core already
// depends on api, so this adds no new edge to the task graph.
tasks.named<Test>("test") {
    val apiJar = project(":api").tasks.named<Jar>("jar").flatMap { it.archiveFile }
    inputs.files(apiJar).withPropertyName("apiJar")
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dbotwithus.test.apiJar=${apiJar.get().asFile.absolutePath}")
    })
}

// NXTCacheLocalOnlyTest scans the host jar (above) and every module's main
// sources for a binding to one of NXTCache.dll's network entry points. The
// sources are inputs so that a binding added anywhere reruns it.
tasks.named<Test>("test") {
    val repoRoot = rootDir.absolutePath
    inputs.files(fileTree(rootDir) { include("*/src/main/java/**/*.java") })
        .withPropertyName("allMainSources")
    systemProperty("botwithus.test.repoRoot", repoRoot)
}

// A real NXTCache.dll against the player's real game cache (read-only), building
// into a temp directory. Needs a DLL with nxt_build_gameval_db:
//   ./gradlew :core:gamevalLocalBuildLiveTest -Dnxtcache.dll=<path> [-Dbotwithus.gameval.cache=<dir>]
val GAMEVAL_LOCAL_BUILD_LIVE_TEST = "com.botwithus.bot.core.gameval.LocalGamevalBuildLiveTest"
tasks.register<Test>("gamevalLocalBuildLiveTest") {
    description = "Build gameval.sqlite from the local game cache with a real NXTCache.dll"
    group = "verification"
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("botwithus.gameval.build.live", "true")
    listOf("nxtcache.dll", "botwithus.gameval.cache").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
    testLogging {
        events("passed", "failed", "skipped", "standard_out")
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching(GAMEVAL_LOCAL_BUILD_LIVE_TEST)
    }
    // The verdict depends on the game cache on disk, which Gradle cannot see.
    outputs.upToDateWhen { false }
}

tasks.register<JavaExec>("benchmark") {
    description = "Run RPC latency benchmark against a live game server"
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.botwithus.bot.core.rpc.RpcBenchmark"
    // Pass CLI args: ./gradlew :core:benchmark --args="-n 2000 --markdown"
}

tasks.register<JavaExec>("snapshotProbe") {
    description = "Smoke-test the shared-memory bridge against a live injected DLL"
    group = "verification"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.botwithus.bot.core.shm.SnapshotProbe"
    // Pass CLI args: ./gradlew :core:snapshotProbe --args="32784"
}

tasks.register<JavaExec>("sceneObjectsProbe") {
    description = "Exercise api.objects().query().namedExact(...).withinDistance(...).nearest() against the live SHM"
    group = "verification"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.botwithus.bot.core.shm.SceneObjectsLiveProbe"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Forward NXTCache locators set on the gradle command line so getLocationType resolves.
    listOf("nxtcache.dll", "nxtcache.path", "nxtcache.live").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
    // Pass CLI args: ./gradlew :core:sceneObjectsProbe --args="32996 8 Tree"
}

tasks.register<JavaExec>("eventPumpProbe") {
    description = "End-to-end check of the slice-3 bridge: pump -> bus -> subscriber"
    group = "verification"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "com.botwithus.bot.core.shm.EventPumpProbe"
}

tasks.register<Test>("nxtCacheResolutionTest") {
    description = "Proves a host with no -D flag opens a usable NXTCache and answers a " +
            "real config-type lookup (requires a deployed NXTCache.dll)"
    group = "verification"
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Forward only what the invoking command line sets. With nothing set the
    // discovery case runs; with -Dnxtcache.path=<dir> the override case runs.
    // Deliberately NOT wired to local.properties: a dev override baked in here
    // would mean the discovery leg never got exercised on a dev box, which is
    // the one leg a shipped install depends on.
    listOf("nxtcache.dll", "nxtcache.path", "nxtcache.live").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.cache.NXTCacheHostResolutionLiveTest")
    }
    // The verdict depends on what is on disk, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("worldwalkerE2ETest") {
    description = "End-to-end Panama upcall test against a real worldwalker.dll + artifact"
    group = "verification"
    useJUnitPlatform()
    // Forward the WW locators to the test JVM. Each class is off without the DLL and
    // its own artifact, so a run without the DLL, or with no artifact, would skip
    // everything and pass. One artifact is enough: it asks for its own class only.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dll = "worldwalker.dll"
    val artifacts = listOf("worldwalker.testArtifact", "worldwalker.f2pArtifact")
    // WorldWalkerTeleportLoadE2ETest also needs the folder with the teleport datasets.
    (artifacts + dll + "worldwalker.teleports").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
    val canTest = dll in systemProperties && artifacts.any { it in systemProperties }
    doFirst {
        if (!canTest) {
            throw GradleException("worldwalkerE2ETest would skip every test: it needs -D$dll=<path> and " +
                    artifacts.joinToString(" or ") { "-D$it=<path>" } + ".")
        }
    }
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.worldwalker.WorldWalkerExecutorE2ETest")
        includeTestsMatching("com.botwithus.bot.core.worldwalker.WorldWalkerFreeToPlayE2ETest")
        includeTestsMatching("com.botwithus.bot.core.worldwalker.WorldWalkerTeleportLoadE2ETest")
    }
    // The verdict depends on the DLL and artifact on disk; Gradle sees only their paths.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("liveDialogSelectTest") {
    description = "Live dialog-option selection by text (MUTATES the game — picks an option in the open 1188 dialog)"
    group = "verification"
    useJUnitPlatform()
    // Own opt-in, separate from liveSmokeTest: this one fires a real click.
    systemProperty("botwithus.smoke.dialog", "true")
    // Choose the option to click: -Dbotwithus.dialog.option="What's wrong?" (unset -> first option).
    System.getProperty("botwithus.dialog.option")?.let { systemProperty("botwithus.dialog.option", it) }
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.impl.LiveDialogSelectTest")
    }
    // The verdict depends on a live game, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("liveDialogContinueTest") {
    description = "Live NPC-chat continue (MUTATES the game — advances the open 1184 'click to continue' page)"
    group = "verification"
    useJUnitPlatform()
    systemProperty("botwithus.smoke.dialog", "true")
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.impl.LiveDialogContinueTest")
    }
    // The verdict depends on a live game, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("liveInputDialogTest") {
    description = "Live withdraw-X / deposit-X through the input dialog (MUTATES the game — moves items " +
            "between backpack and bank, then back)"
    group = "verification"
    useJUnitPlatform()
    systemProperty("botwithus.smoke.input", "true")
    // -Dbotwithus.harness.pid=<pid> -Dbotwithus.input.item=<id> -Dbotwithus.input.amount=<n>
    // -Dbotwithus.input.openBank=<actionId>,<locId>,<x>,<y>
    listOf("item", "amount", "openBank").forEach { key ->
        System.getProperty("botwithus.input.$key")?.let { systemProperty("botwithus.input.$key", it) }
    }
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.impl.LiveInputDialogTest")
    }
    // The verdict depends on a live game, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("liveIscTeardownTest") {
    description = "Live check that a stopped script stops handling ISC messages " +
            "(read-only — publishes on an internal channel, never touches the game)"
    group = "verification"
    useJUnitPlatform()
    systemProperty("botwithus.smoke.live", "true")
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.impl.LiveIscTeardownSmokeTest")
    }
    // The verdict depends on a live game, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("liveSmokeTest") {
    description = "Live-producer smoke tests (requires NXTLibrary DLL injected into a running game)"
    group = "verification"
    useJUnitPlatform()
    systemProperty("botwithus.smoke.live", "true")
    // LiveVariableApiSmokeTest's varbit checks load NXTCache.dll via Panama, which
    // needs native access enabled; forward the cache locators from the invoking
    // command line (e.g. -Dnxtcache.dll=<...> -Dnxtcache.path=<dir>). Harmless for
    // the other live tests, which don't touch the cache. nxtcache.live is forwarded
    // only so that setting it is refused loudly: the host never reads the cache
    // over the network.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    listOf("nxtcache.dll", "nxtcache.path", "nxtcache.live").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.impl.snapshot.LiveLocationsSmokeTest")
        includeTestsMatching("com.botwithus.bot.core.impl.snapshot.LiveDynamicRegionSmokeTest")
        includeTestsMatching("com.botwithus.bot.core.impl.snapshot.LiveOpenInterfacesSmokeTest")
        includeTestsMatching("com.botwithus.bot.core.rpc.LiveStaleRpcSmokeTest")
        includeTestsMatching("com.botwithus.bot.core.rpc.LiveRetiredWalkerRpcTest")
        includeTestsMatching("com.botwithus.bot.core.impl.LiveComponentApiSmokeTest")
        includeTestsMatching("com.botwithus.bot.core.impl.LiveVariableApiSmokeTest")
    }
    // The verdict depends on a live game, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("harnessTest") {
    description = "Live tests selected by an integration harness (requires an injected agent). " +
            "Narrow the set with -PharnessTests=<pattern>; the default runs the whole Live* family."
    group = "verification"
    useJUnitPlatform()
    systemProperty("botwithus.smoke.live", "true")
    // Same native-access and cache-locator forwarding as liveSmokeTest: the
    // harness may point these at a dev build rather than ~/.botwithus/native.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // botwithus.harness.pid is forwarded to every Test task above, and scopes
    // every live test to the one client the rest of the run is testing.
    // botwithus.live.expectOpenIfaces names the
    // interfaces the caller opened first, for LiveOpenInterfacesSmokeTest, and
    // botwithus.live.expectOpenIfaceTypes the open type each must have (<id>:<type>).
    listOf("nxtcache.dll", "nxtcache.path", "nxtcache.live", "botwithus.gameval",
           "worldwalker.dll", "worldwalker.artifact", "worldwalker.teleports", "botwithus.live.walks",
           "botwithus.live.groundItems", "botwithus.live.groundItemId",
           "botwithus.live.expectOpenIfaces",
           "botwithus.live.expectOpenIfaceTypes", "botwithus.live.inventoryOps",
           "botwithus.live.dropItemId", "botwithus.live.combatHud",
           "botwithus.live.lodestones", "botwithus.live.clientState",
           "botwithus.live.protectedAccount", "botwithus.live.tierTwo",
           "botwithus.live.leaveWorld", "botwithus.live.cacheReads",
           "botwithus.live.cacheHoldMs", "botwithus.live.sessionPacing",
           "botwithus.varp.lobby").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    // Unlike liveSmokeTest this does not enumerate class names: a change that
    // ships a new Live*Test must be runnable without editing this file, or the
    // harness stops being the thing you reach for.
    filter {
        includeTestsMatching((project.findProperty("harnessTests") as String?) ?: "*Live*")
    }
    // The verdict depends on a live game, not on the inputs Gradle can see, so
    // a cached "up-to-date" here would be a lie.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("sdnValidationTest") {
    description = "SDN encrypted-script validation against the custom JDK " +
            "(requires the patched jdk25u image)"
    group = "verification"
    useJUnitPlatform()

    // The root toolchain pins language version 25, and the patched jdk25u is
    // ALSO 25 — so Gradle is free to resolve some other JDK 25 and the tests
    // would skip on the assumeTrue(sdnClassLoaderPresent()) gate while looking
    // like they ran. Pin the JVM explicitly instead of trusting resolution.
    val sdnJdk = project.localProperty("sdn.jdk", "SDN_JDK")
    if (sdnJdk != null) {
        val exe = if (System.getProperty("os.name").startsWith("Windows")) ".exe" else ""
        executable = "$sdnJdk/bin/java$exe"
    }

    testLogging {
        events("passed", "failed", "skipped", "standard_out", "standard_error")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }

    doFirst {
        if (sdnJdk == null) {
            logger.warn("sdnValidationTest: no `sdn.jdk` set — falling back to the Gradle " +
                    "toolchain JVM, which is probably NOT the patched JDK. Every test will " +
                    "skip. Set -Psdn.jdk=<path to build/*/images/jdk> or add sdn.jdk to " +
                    "local.properties.")
        } else {
            logger.lifecycle("sdnValidationTest: using JVM at $sdnJdk")
        }
    }

    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching("com.botwithus.bot.core.crypto.SdnForgedEnvelopeTest")
    }
}

// ── Producer wire header ───────────────────────────────────────────────────

val PRODUCER_HEADER_DRIFT_TEST = "com.botwithus.bot.core.shm.ProducerHeaderDriftTest"

// Layout against NXTLibrary's SharedLayout.h at the revision the host is bound
// to (ProducerHeaderDriftTest.BOUND_PRODUCER_SHA), or at -Pbotwithus.producer.rev.
// Needs a producer checkout:
//   ./gradlew :core:producerHeaderDriftTest -Pbotwithus.producer.repo=<path> [-Pbotwithus.producer.rev=<sha>]
// It defaults to the sibling ../NXTLibrary and fails when there is none.
tasks.register<Test>("producerHeaderDriftTest") {
    description = "Compare Layout with the producer's SharedLayout.h at the bound revision"
    group = "verification"
    useJUnitPlatform()
    val repo = (project.findProperty("botwithus.producer.repo") as String?)
        ?: rootProject.projectDir.resolve("../NXTLibrary").absolutePath
    systemProperty("botwithus.producer.repo", repo)
    (project.findProperty("botwithus.producer.rev") as String?)?.let {
        systemProperty("botwithus.producer.rev", it)
    }
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching(PRODUCER_HEADER_DRIFT_TEST)
    }
    // The verdict depends on another repository, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

// ── Launcher protocol (launcher ADR 0007, A6) ──────────────────────────────

val LAUNCHER_DRIFT_TEST = "com.botwithus.bot.core.launcher.LauncherFixtureDriftTest"
val LAUNCHER_SCOPE_LIVE_TEST = "com.botwithus.bot.core.launcher.LauncherScopeLiveTest"
val DEV_SCOPE_PROPERTY = "botwithus.dev.serviceScope"

// The vendored fixtures (src/test/resources/launcher-protocol) against the
// launcher repository at the sha VENDOR.md names. Needs a launcher checkout:
//   ./gradlew :core:launcherFixtureDriftTest [-Pbotwithus.launcher.repo=<path>]
// It defaults to the sibling ../BotWithUs-Launcher and fails when there is none.
tasks.register<Test>("launcherFixtureDriftTest") {
    description = "Compare the vendored launcher protocol fixtures with the launcher repo"
    group = "verification"
    useJUnitPlatform()
    val repo = (project.findProperty("botwithus.launcher.repo") as String?)
        ?: rootProject.projectDir.resolve("../BotWithUs-Launcher").absolutePath
    systemProperty("botwithus.launcher.repo", repo)
    testLogging {
        events("passed", "failed", "skipped")
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching(LAUNCHER_DRIFT_TEST)
    }
    // The verdict depends on another repository, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

// The service scope read through Panama, against whoami and tasklist and any
// visible real-scope service pipe. Windows only:
//   ./gradlew :core:launcherLiveTest
tasks.register<Test>("launcherLiveTest") {
    description = "Check the launcher service scope on this Windows session"
    group = "verification"
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    testLogging {
        events("passed", "failed", "skipped", "standard_out")
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter {
        includeTestsMatching(LAUNCHER_SCOPE_LIVE_TEST)
    }
    // The verdict depends on this Windows session, not on inputs Gradle can see.
    outputs.upToDateWhen { false }
}

// A development tool for the launcher acceptance runs (FullPipeDriver): drives
// the service's full pipe for the few calls a host test cannot make itself.
//   ./gradlew :core:launcherFullPipe --args="hosts"
// Add -Dbotwithus.dev.serviceScope=true to the JVM (and BWU_DEV_SVC_SCOPE to the
// environment) to reach a sandboxed Debug service.
tasks.register<JavaExec>("launcherFullPipe") {
    description = "Drive the launcher service's full pipe (development tool)"
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.botwithus.bot.core.launcher.FullPipeDriver"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    System.getProperty(DEV_SCOPE_PROPERTY)?.let { systemProperty(DEV_SCOPE_PROPERTY, it) }
}

// A manual check of voice input on a real microphone (Windows): prints each of
// "hello bot" / "stop" it hears from the default recording device, until "stop".
//   ./gradlew :core:voiceDemo [--args="<seconds>"]
tasks.register<JavaExec>("voiceDemo") {
    description = "Listen on the default microphone for \"hello bot\" / \"stop\" and print what is heard"
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.botwithus.bot.core.voice.VoiceListenDemo"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
