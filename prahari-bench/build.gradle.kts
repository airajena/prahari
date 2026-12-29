// prahari-bench holds the JMH micro-benchmarks and the load harness.
// Micro-benchmarks:  ./gradlew :prahari-bench:jmh
// Everything else:   prahari-bench/scripts/run.sh

plugins {
    application
    alias(libs.plugins.jmh)
}

dependencies {
    implementation(project(":prahari-core"))
    implementation(project(":prahari-proto"))
    implementation(project(":prahari-sim"))
    implementation(libs.hdrhistogram)
    implementation(libs.lettuce)

    testImplementation(libs.testcontainers)
}

application {
    mainClass = "io.github.airajena.prahari.bench.LoadBenchmark"
}

jmh {
    jmhVersion = libs.versions.jmh
    resultFormat = "JSON"
    // Bytes allocated per call, next to the time.
    profilers = listOf("gc")
    // Only some of them: -Pjmh=Distinct
    providers.gradleProperty("jmh").orNull?.let { includes = listOf(it) }
}

tasks.register<JavaExec>("journalBenchmark") {
    group = "benchmark"
    description = "Measures journal throughput and fsync times on this machine's disk."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.bench.JournalBenchmark"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
}

tasks.register<JavaExec>("recoveryBenchmark") {
    group = "benchmark"
    description = "Measures recovery from a 24-hour journal of 5 million decisions (NFR-8)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.bench.RecoveryBenchmark"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    maxHeapSize = "4g"
}
