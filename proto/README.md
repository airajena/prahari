# proto

Protocol Buffers definitions for the gRPC decision API. The contract is explained in [docs/05-api-spec.md](../docs/05-api-spec.md). `prahari-proto` generates the Java code from it. Its `ContractTest` fails if a field changes, because callers rely on them.
