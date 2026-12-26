// prahari-bench holds JMH micro-benchmarks and the macro load harness (M12).
// Run the micro-benchmarks with:  ./gradlew :prahari-bench:jmh

plugins {
    alias(libs.plugins.jmh)
}

dependencies {
    implementation(project(":prahari-core"))
    implementation(project(":prahari-sim"))
}

jmh {
    jmhVersion = libs.versions.jmh
    resultFormat = "JSON"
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
