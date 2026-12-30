#!/usr/bin/env bash
# From the root of the repository, with JAVA_HOME set to a JDK 25:
RUNS= RATES="1000 5000 10000 15000 20000" WARM_UP=8 SECONDS_MEASURED=12 prahari-bench/scripts/run.sh grpc
