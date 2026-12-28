// prahari-server wires the engine to the outside world: the Spring Boot admin API and,
// from M9 on, the gRPC decision server.

plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":prahari-core"))
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.webmvc)
    implementation(libs.spring.boot.jdbc)
    implementation(libs.spring.boot.flyway)
    implementation(libs.spring.boot.actuator)
    implementation(libs.flyway.postgresql)
    implementation(libs.micrometer.prometheus)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":prahari-sim"))
    testImplementation(libs.spring.boot.test)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.postgresql)
}

// Settings come from the environment, see .env.example. Paths are relative to the project folder.
tasks.bootRun {
    workingDir = rootDir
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
    maxParallelForks = 1
    jvmArgs("-XX:TieredStopAtLevel=1")
}
