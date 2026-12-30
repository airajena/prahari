// prahari-sim generates labelled traffic (honest users and fraud scenarios) and
// profile history, and hosts the open-loop load sender.

plugins {
    application
}

dependencies {
    implementation(project(":prahari-core"))
    implementation(project(":prahari-proto"))
    implementation(libs.grpc.services)
    implementation(libs.grpc.netty)
    implementation(libs.hdrhistogram)
    implementation(libs.kafka.clients)
    implementation(libs.postgresql)
    runtimeOnly(libs.slf4j.nop) // the Kafka client wants to log, and complains if nobody listens

    testImplementation(libs.grpc.inprocess)
}

application {
    mainClass = "io.github.airajena.prahari.sim.SimulatorCli"
    // ZGC, or the sender itself would stop for up to 22 ms now and then (09 §7.3).
    applicationDefaultJvmArgs = listOf("-Dstdout.encoding=UTF-8", "-XX:+UseZGC")
}

tasks.register<JavaExec>("decisionDemo") {
    group = "application"
    description = "Runs 100,000 simulated requests in-process, then again with one shard stalled (M4 demo)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.sim.DecisionDemo"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    jvmArgs("-Dstdout.encoding=UTF-8")
}

tasks.register<JavaExec>("crashDemo") {
    group = "application"
    description = "Kills a running engine and shows what its journal kept (M5 demo)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.sim.CrashDemo"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    jvmArgs("-Dstdout.encoding=UTF-8")
}

tasks.register<JavaExec>("recoveryDemo") {
    group = "application"
    description = "Kills a running engine, restarts it from its journal and compares the counters (M6 demo)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.sim.RecoveryDemo"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    jvmArgs("-Dstdout.encoding=UTF-8")
}

tasks.register<JavaExec>("trafficDemo") {
    group = "application"
    description = "Simulates one day of 50,000 users with fraud and prints who got which answer (M7 demo)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.sim.SimulatorCli"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    jvmArgs("-Dstdout.encoding=UTF-8")
    // The temporary folder, because the project may be in a synced one, which makes fsync slow.
    val dir = File(System.getProperty("java.io.tmpdir"), "prahari-traffic-demo/${System.currentTimeMillis()}")
    args("run", "--mode", "fast-forward", "--seed", "42", "--rate", "natural", "--duration", "24h")
    args("--users", "50000", "--out", dir.path, "--labels-dir", dir.path)
}
