// prahari-sim generates labelled traffic (honest users and fraud scenarios),
// profile history, and hosts the open-model load sender (M7).

dependencies {
    implementation(project(":prahari-core"))
}

tasks.register<JavaExec>("decisionDemo") {
    group = "application"
    description = "Runs 100,000 in-process decisions, then again with one shard stalled (M4 demo)."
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
