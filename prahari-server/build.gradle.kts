// prahari-server wires the engine to the outside world: the gRPC decision server and the Spring Boot
// admin API.

plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":prahari-core"))
    implementation(project(":prahari-proto"))
    implementation(libs.grpc.netty)
    implementation(libs.grpc.services)
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.webmvc)
    implementation(libs.spring.boot.jdbc)
    implementation(libs.spring.boot.flyway)
    implementation(libs.spring.boot.actuator)
    implementation(libs.flyway.postgresql)
    implementation(libs.micrometer.prometheus)
    implementation(libs.kafka.clients)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":prahari-sim"))
    testImplementation(testFixtures(project(":prahari-core")))
    testImplementation(libs.spring.boot.test)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(libs.postgresql)
}

// ZGC, because the default collector stops everything for up to 22 ms, longer than the time limit
// (09 §7.3). After running out of memory nothing can be trusted, so the process ends (FM-JVM-3).
val serverJvmArgs = listOf("-XX:+UseZGC", "-XX:+ExitOnOutOfMemoryError", "-XX:+HeapDumpOnOutOfMemoryError")

// Settings come from the environment, see .env.example. Paths are relative to the project folder.
tasks.bootRun {
    workingDir = rootDir
    // By default Spring tells Java to compile quickly instead of well, which makes decisions slower.
    optimizedLaunch = false
    jvmArgs(serverJvmArgs)
    // Plain text on the console. SPRING_PROFILES_ACTIVE turns this off.
    systemProperty("spring.profiles.default", "dev")
}

tasks.register<JavaExec>("generateApiKey") {
    group = "application"
    description = "Creates an admin API key: --args=\"<name>\""
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.airajena.prahari.server.web.GenerateApiKey"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
}

// Most of the time goes into starting Spring on a cold JVM. So all tests share one JVM, and with it one
// Postgres container, and the JVM compiles quickly instead of thoroughly.
tasks.test {
    // The stress tests of the core keep every processor busy for more than a minute. A server beside them
    // misses its 20 ms time limit all the time.
    mustRunAfter(":prahari-core:test")
    maxParallelForks = 1
    jvmArgs("-XX:TieredStopAtLevel=1")
    // Short by default. For the full versions, see the tests that read these.
    for (name in listOf("prahari.crash.runs", "prahari.deadline.seconds", "prahari.e2e.seconds", "prahari.backtest.rate")) {
        providers.systemProperty(name).orNull?.let {
            systemProperty(name, it)
            outputs.upToDateWhen { false }
        }
    }
}
