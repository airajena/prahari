// prahari-core is the engine: counters, shards, rules, journal, replay.
// It must stay framework-free (NFR-13), so it can be tested and benchmarked
// without Spring or any web stack on the classpath.

plugins {
    `java-test-fixtures`
}

dependencies {
    implementation(libs.agrona)
    implementation(libs.hash4j)
    implementation(libs.jctools)
    implementation(libs.caffeine)
}

val forbiddenGroups = listOf("org.springframework", "io.micrometer", "jakarta.servlet", "io.grpc")

val verifyFrameworkFree = tasks.register("verifyFrameworkFree") {
    group = "verification"
    description = "Fails if prahari-core depends on a web or app framework (NFR-13)."
    val runtime = configurations.named("runtimeClasspath")
    inputs.files(runtime)
    doLast {
        val offenders = runtime.get().incoming.resolutionResult.allComponents
            .mapNotNull { it.moduleVersion }
            .filter { mv -> forbiddenGroups.any { mv.group.startsWith(it) } }
            .map { "${it.group}:${it.name}:${it.version}" }
        if (offenders.isNotEmpty()) {
            throw GradleException("prahari-core must stay framework-free (NFR-13). Found: $offenders")
        }
    }
}

// NFR-13: at least 80% of the lines of the engine run in its tests.
val verifyCoverage = tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    dependsOn("test")
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

tasks.named("check") {
    dependsOn(verifyFrameworkFree, verifyCoverage)
}

// Stress tests run a CI-sized load by default. Pass -Dprahari.stress.messagesPerProducer=10000000
// on the Gradle command line for the full M2 acceptance run.
tasks.test {
    providers.systemProperty("prahari.stress.messagesPerProducer").orNull?.let {
        systemProperty("prahari.stress.messagesPerProducer", it)
    }
}

// The crash test kills a real process twice by default. Pass -Dprahari.crash.runs=50 for the full run.
tasks.test {
    providers.systemProperty("prahari.crash.runs").orNull?.let {
        systemProperty("prahari.crash.runs", it)
        outputs.upToDateWhen { false }
    }
}

// Seeded runs, small enough for every build. Nightly: -Dprahari.determinism.seeds=5000 -Dprahari.sim.seeds=10000.
tasks.test {
    for (name in listOf("prahari.determinism.seeds", "prahari.sim.seeds")) {
        providers.systemProperty(name).orNull?.let {
            systemProperty(name, it)
            outputs.upToDateWhen { false }
        }
    }
}

tasks.register<JavaExec>("simulate") {
    group = "verification"
    description = "Runs simulation seeds: --args=\"--seed 0x... --mode DETERMINISTIC|REAL_THREADS --seeds <count>\""
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.core.replay.Simulate"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
}

// Rule golden files: ./gradlew :prahari-core:test -PupdateGolden rewrites the .expected files.
tasks.test {
    if (providers.gradleProperty("updateGolden").isPresent) {
        systemProperty("prahari.updateGolden", "true")
        outputs.upToDateWhen { false }
    }
}

tasks.register<JavaExec>("journalInspect") {
    group = "application"
    description = "Prints decisions from a journal: --args=\"<dir> request <id> | decision <id> | last <count>\""
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.core.journal.JournalInspect"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    jvmArgs("-Dstdout.encoding=UTF-8")
}
