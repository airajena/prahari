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
