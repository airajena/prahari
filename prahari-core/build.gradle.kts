// prahari-core is the engine: counters, shards, rules, journal, replay.
// It must stay framework-free (NFR-13), so it can be tested and benchmarked
// without Spring or any web stack on the classpath.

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

tasks.named("check") {
    dependsOn(verifyFrameworkFree)
}

// Stress tests run a CI-sized load by default. Pass -Dprahari.stress.messagesPerProducer=10000000
// on the Gradle command line for the full M2 acceptance run.
tasks.test {
    providers.systemProperty("prahari.stress.messagesPerProducer").orNull?.let {
        systemProperty("prahari.stress.messagesPerProducer", it)
    }
}

// Rule golden files: ./gradlew :prahari-core:test -PupdateGolden rewrites the .expected files.
tasks.test {
    if (providers.gradleProperty("updateGolden").isPresent) {
        systemProperty("prahari.updateGolden", "true")
        outputs.upToDateWhen { false }
    }
}
