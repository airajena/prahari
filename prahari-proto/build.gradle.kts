// The contract of the decision API: decision.proto and the Java classes generated from it, used by the
// server and by its callers.

plugins {
    `java-library`
    alias(libs.plugins.protobuf)
}

dependencies {
    api(platform(libs.grpc.bom))
    api(libs.grpc.protobuf)
    api(libs.grpc.stub)
    api(libs.protobuf.java)
}

sourceSets {
    main {
        proto {
            setSrcDirs(listOf(rootProject.file("proto")))
        }
    }
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
    }
    plugins {
        create("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}"
        }
    }
    generateProtoTasks {
        all().configureEach {
            plugins {
                create("grpc")
            }
        }
    }
}

// Generated code is not ours to keep free of warnings.
tasks.compileJava {
    options.compilerArgs.removeAll(listOf("-Xlint:all", "-Werror"))
}

// ContractTest compares the .proto file with the API spec.
tasks.test {
    val spec = rootProject.file("docs/05-api-spec.md")
    val proto = rootProject.file("proto/prahari/v1/decision.proto")
    inputs.files(spec, proto)
    systemProperty("prahari.apiSpec", spec.path)
    systemProperty("prahari.proto", proto.path)
}
