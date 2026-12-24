// prahari-server wires the engine to the outside world: the gRPC decision
// server and the Spring Boot admin API. Both arrive in later milestones (M8, M9).

dependencies {
    implementation(project(":prahari-core"))
}
