#!/usr/bin/env bash
# Runs one experiment of the benchmark plan (docs/09) and writes its result folder.
#
#   prahari-bench/scripts/run.sh <experiment> [result folder]
#
# Experiments: engine grpc redis locks queues gc shards publish commit pairs recovery snapshots hotkeys backtest outcomes
# Every run is a new JVM. Configurations take turns, so that a laptop getting warm hits all of them alike.
#
# JAVA_HOME must be a JDK 25. redis, grpc, backtest and outcomes need Docker for throwaway containers, about 1 GB of memory for it.
# Shorter or longer: RUNS=3 SECONDS_MEASURED=12 WARM_UP=8. Only some rates: RATES="1000 5000".
set -euo pipefail
cd "$(dirname "$0")/../.."

experiment=${1:?which experiment? See the top of this script}
out=${2:-prahari-bench/results/$(date +%F)-$experiment}
warm_up=${WARM_UP:-8}
measured=${SECONDS_MEASURED:-12}
java=$JAVA_HOME/bin/java
# Not as an option: on Windows, java would replace the * in the arguments that QuietRun passes on.
export CLASSPATH="prahari-bench/build/install/prahari-bench/lib/*"
usual=(-XX:+UseZGC) # like the server, see Experiment 4
flags=(-Xms1300m -Xmx1300m -XX:+AlwaysPreTouch)

temp=$(mktemp -d)
command -v cygpath > /dev/null && temp=$(cygpath -m "$temp")
stop=()
cleanup() {
  for command in "${stop[@]}"; do eval "$command" > /dev/null 2>&1 || true; done
  rm -rf "$temp"
}
trap cleanup EXIT

if [ -e "$out" ]; then
  echo "$out exists already; give another folder" >&2
  exit 1
fi
./gradlew --no-daemon -q :prahari-bench:installDist
mkdir -p "$out/raw"
bash prahari-bench/scripts/capture-env.sh "$java" "${flags[*]} ${usual[*]} (unless the configuration says otherwise)" > "$out/env.txt"

# One day of history, so that runs start with the counters of 200,000 users instead of empty ones.
day() {
  day=${DAY_JOURNAL:-$temp/day}
  [ -d "$day" ] || "$java" -Xmx1300m io.github.airajena.prahari.bench.RecoveryBenchmark --rate 0 --dir "$day"
}

# quiet <command>: waits until no other program is busy, and repeats a run that another program disturbed.
again=: # what to do before the repetition
quiet() {
  local code
  while true; do
    [ ! -f "$out/runs.csv" ] || cp "$out/runs.csv" "$temp/runs-before.csv"
    code=0
    "$java" -Xmx48m -XX:+UseSerialGC io.github.airajena.prahari.bench.QuietRun "$@" || code=$?
    [ "$code" = 75 ] || return "$code"
    if [ -f "$temp/runs-before.csv" ]; then cp "$temp/runs-before.csv" "$out/runs.csv"; else rm -f "$out/runs.csv"; fi
    echo "once more"
    "$again"
  done
}

# one <run> <config> <rate> [load benchmark options, then -- and JVM flags]
one() {
  local run=$1 config=$2 rate=$3 options=() jvm=()
  shift 3
  while [ $# -gt 0 ] && [ "$1" != "--" ]; do options+=("$1"); shift; done
  [ $# -gt 0 ] && shift
  jvm=("$@")
  [ ${#jvm[@]} -gt 0 ] || jvm=("${usual[@]}")
  quiet "$java" "${flags[@]}" "${jvm[@]}" io.github.airajena.prahari.bench.LoadBenchmark \
    --out "$out" --experiment "$experiment" --config "$config" --run "$run" --rate "$rate" \
    --warm-up "$warm_up" --seconds "$measured" "${options[@]}" 2> "$temp/errors.txt" \
    || { cat "$temp/errors.txt" >&2; echo "run $run of $config at $rate/s failed" >&2; exit 1; }
}

engine() { one "$1" "$2" "$3" --level engine --recover-from "$day" "${@:4}"; }
counters() { one "$1" "$2" "$3" --level counters "${@:4}"; }

# Redis and the JVM that asks it, both in Linux containers that share one network. On Windows and macOS a JVM outside
# would reach Redis only through Docker's proxy, which costs more time than Redis itself. The heap is small because
# Docker's virtual machine is: with 500 MB of 1.5 GB it ran out of memory and Redis stood still for up to a second.
start_redis() {
  docker run -d --rm --name prahari-bench-redis redis:8 --save "" > /dev/null
  stop+=("docker stop prahari-bench-redis")
  until docker exec prahari-bench-redis redis-cli ping > /dev/null 2>&1; do sleep 0.3; done
  docker run --rm eclipse-temurin:25-jdk java -version 2>&1 | sed -n 's/^OpenJDK Runtime/runs in Linux containers with: OpenJDK Runtime/p' >> "$out/env.txt"
}
# in_linux <run> <config> <rate> [load benchmark options]
in_linux() {
  MSYS_NO_PATHCONV=1 quiet docker run --rm --cap-add SYS_NICE --network container:prahari-bench-redis \
    -v "$(host_path prahari-bench/build/install/prahari-bench/lib):/lib-bench:ro" -v "$(host_path "$out"):/out" \
    eclipse-temurin:25-jdk java -Xms256m -Xmx256m -XX:+AlwaysPreTouch -XX:ThreadPriorityPolicy=1 "${usual[@]}" -cp "/lib-bench/*" \
    io.github.airajena.prahari.bench.LoadBenchmark --out /out --experiment "$experiment" --config "$2" --run "$1" \
    --rate "$3" --warm-up "$warm_up" --seconds "$measured" --level counters "${@:4}" 2> "$temp/errors.txt" \
    || { tail -20 "$temp/errors.txt" >&2; echo "run $1 of $2 at $3/s failed" >&2; exit 1; }
}
host_path() {
  local path
  path=$(cd "$1" && pwd)
  if command -v cygpath > /dev/null; then cygpath -m "$path"; else echo "$path"; fi
}

# What a server needs: its jar, an API key and a Postgres with the example rules.
prepare_server() {
  ./gradlew --no-daemon -q :prahari-server:bootJar :prahari-sim:installDist
  local key_text
  jar=$(ls prahari-server/build/libs/*.jar | grep -v plain)
  PRAHARI_DB_PASSWORD=$(head -c 18 /dev/urandom | base64 | tr -d '/+=')
  export PRAHARI_DB_PASSWORD PRAHARI_DB_USER=prahari PRAHARI_DB_URL=jdbc:postgresql://127.0.0.1:15432/prahari
  POSTGRES_PASSWORD=$PRAHARI_DB_PASSWORD docker run -d --rm --name prahari-bench-postgres \
    -e POSTGRES_USER=prahari -e POSTGRES_DB=prahari -e POSTGRES_PASSWORD -p 127.0.0.1:15432:5432 postgres:17 > /dev/null
  stop=(stop_server "docker stop prahari-bench-postgres" "${stop[@]}")
  key_text=$(./gradlew --no-daemon -q :prahari-server:generateApiKey --args=bench | tr -d '\r')
  PRAHARI_API_KEY=$(grep -o 'prh_[A-Za-z0-9_-]*' <<< "$key_text")
  PRAHARI_ADMIN_KEYS=$(grep -o 'bench:[0-9a-f]*' <<< "$key_text")
  export PRAHARI_API_KEY PRAHARI_ADMIN_KEYS PRAHARI_ADMIN_PORT=18080 PRAHARI_DECISION_PORT=19090
  export PRAHARI_LOG_DIR=$temp/logs PRAHARI_LABELS_DIR=$temp/labels
  mkdir -p "$PRAHARI_LABELS_DIR"
  start_server
  prahari-sim/build/install/prahari-sim/bin/prahari-sim rules --admin http://127.0.0.1:18080
}

# In its own process and with an empty data folder, so that no run finds anything of the one before.
start_server() {
  export PRAHARI_DATA_DIR
  PRAHARI_DATA_DIR=$(mktemp -d "$temp/data-XXXXXX")
  "$java" -Xms900m -Xmx900m -XX:+AlwaysPreTouch "${usual[@]}" -jar "$jar" > "$temp/server.txt" 2>&1 &
  server=$!
  for _ in $(seq 120); do
    curl -fs http://127.0.0.1:18080/api/v1/health > /dev/null 2>&1 && return
    kill -0 "$server" 2> /dev/null || break
    sleep 0.5
  done
  tail -20 "$temp/server.txt" >&2
  exit 1
}
stop_server() {
  [ -n "${server:-}" ] || return 0
  kill "$server" 2> /dev/null || true
  wait "$server" 2> /dev/null || true
  rm -rf "$PRAHARI_DATA_DIR"
  server=
}
fresh_server() {
  stop_server
  start_server
}
grpc() {
  one "$1" "$2" "$3" --level grpc --target 127.0.0.1:19090 "${@:4}" -- "${usual[@]}" -Xms500m -Xmx500m
}

case "$experiment" in
  engine)
    day
    for run in $(seq "${RUNS:-5}"); do
      for rate in ${RATES:-1000 5000 10000 20000 40000}; do engine "$run" "6 shards" "$rate"; done
    done
    ;;
  grpc)
    prepare_server
    again=fresh_server
    for run in $(seq "${RUNS:-5}"); do
      for rate in ${RATES:-1000 5000 10000 20000}; do
        fresh_server
        grpc "$run" "whole server" "$rate"
      done
    done
    ;;
  redis)
    start_redis
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-1000 2500 5000}; do
        in_linux "$run" "Prahari" "$rate" --store shards
        in_linux "$run" "Redis" "$rate" --store redis --redis redis://127.0.0.1:6379
      done
      for threads in 1 8 32; do
        in_linux "$run" "Redis, $threads threads" 0 --store redis --redis redis://127.0.0.1:6379 --threads "$threads"
      done
    done
    ;;
  locks)
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-1000 5000 20000}; do
        for store in shards locks map; do counters "$run" "$store" "$rate" --store "$store"; done
      done
      for threads in 8 32 128; do
        for store in shards locks map; do
          counters "$run" "$store, $threads threads" 0 --store "$store" --threads "$threads"
        done
      done
    done
    ;;
  queues)
    day
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-5000 20000}; do
        for queue in ARRAY_BLOCKING JCTOOLS PRAHARI_RING; do engine "$run" "$queue" "$rate" --queue "$queue"; done
      done
    done
    ;;
  gc)
    day
    for run in $(seq "${RUNS:-5}"); do
      for rate in ${RATES:-5000 20000}; do
        engine "$run" "G1" "$rate" -- -XX:+UseG1GC
        engine "$run" "G1 with a 5 ms goal" "$rate" -- -XX:+UseG1GC -XX:MaxGCPauseMillis=5
        engine "$run" "ZGC" "$rate" -- -XX:+UseZGC
      done
    done
    ;;
  shards)
    day
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-5000 20000}; do
        for shards in 1 2 4 6 8; do engine "$run" "$shards shards" "$rate" --shards "$shards"; done
      done
    done
    ;;
  publish)
    day
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-5000}; do
        engine "$run" "no publishes" "$rate"
        for every in 1000 100 10; do
          engine "$run" "one every $every ms" "$rate" --publish-every-millis "$every"
        done
      done
    done
    ;;
  commit)
    day
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-5000 20000}; do
        for millis in 1 5 20; do engine "$run" "every $millis ms" "$rate" --commit-millis "$millis"; done
        engine "$run" "every record" "$rate" --commit-records 1
      done
    done
    ;;
  pairs)
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-5000 20000}; do
        counters "$run" "by key" "$rate" --store shards
        counters "$run" "pairs with their user" "$rate" --store shards-by-user
      done
      counters "$run" "by key, 32 threads" 0 --store shards --threads 32
      counters "$run" "pairs with their user, 32 threads" 0 --store shards-by-user --threads 32
    done
    ;;
  recovery)
    recovery() { "$java" -Xmx3g "${usual[@]}" io.github.airajena.prahari.bench.RecoveryBenchmark "$@"; }
    for hours in 6 12 24; do recovery --hours "$hours" --dir "$temp/journal-$hours"; done
    for run in $(seq "${RUNS:-5}"); do
      for hours in 6 12 24; do
        for use in full snapshots; do
          rm -f "$temp/recovery.csv"
          again=nothing_kept
          nothing_kept() { rm -f "$temp/recovery.csv"; }
          quiet "$java" -Xmx3g "${usual[@]}" io.github.airajena.prahari.bench.RecoveryBenchmark \
            --hours "$hours" --dir "$temp/journal-$hours" --use "$use" --out "$temp/recovery.csv"
          [ -f "$out/recovery.csv" ] || head -1 "$temp/recovery.csv" > "$out/recovery.csv"
          tail -n +2 "$temp/recovery.csv" >> "$out/recovery.csv"
        done
      done
    done
    recovery --chart "$out/recovery.csv"
    ;;
  snapshots)
    day
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-5000 20000}; do
        engine "$run" "no snapshots" "$rate"
        engine "$run" "all shards every 3 s" "$rate" --snapshot-every-millis 3000
      done
    done
    ;;
  hotkeys)
    day
    hot=(--hot-percent 60)
    # The second half is a model: every message takes 80 µs longer, so that one shard is not enough for the payee.
    for run in $(seq "${RUNS:-3}"); do
      for rate in ${RATES:-20000}; do
        for micros in 0 80; do
          name=$([ "$micros" = 0 ] && echo "real shards" || echo "shards slowed by $micros µs")
          engine "$run" "$name, usual traffic" "$rate" --shard-micros "$micros"
          engine "$run" "$name, 60% to one payee" "$rate" --shard-micros "$micros" "${hot[@]}"
          engine "$run" "$name, 60% to one split payee" "$rate" --shard-micros "$micros" "${hot[@]}" --split-hot true
        done
      done
    done
    ;;
  backtest)
    prepare_server
    now=$(date -u +%FT%TZ)
    # A new server and something in its journal that a back-test can go through
    server_with_history() {
      again=fresh_server
      fresh_server
      warm_up=4 grpc 0 "history" 5000
      again=server_with_history
    }
    for run in $(seq "${RUNS:-3}"); do
      server_with_history
      grpc "$run" "alone" "${RATES:-5000}"
      server_with_history
      (while sleep 2; do # often enough that one is always running
        curl -s -o /dev/null -H "X-Api-Key: $PRAHARI_API_KEY" -H "Content-Type: application/json" \
          http://127.0.0.1:18080/api/v1/backtests -d '{"from": "'"$now"'", "to": "'"$(date -u +%FT%TZ)"'",
          "rules": [{"inline": {"id": "TRY", "checkpoint": "PAYMENT", "action": "REVIEW", "condition": "distinct_payers(payee, 1h) >= 10"}}]}'
      done) &
      tests=$!
      grpc "$run" "with a back-test" "${RATES:-5000}"
      kill "$tests"
      wait "$tests" 2> /dev/null || true
    done
    ;;
  outcomes)
    docker run -d --rm --name prahari-bench-kafka -p 127.0.0.1:19092:19092 \
      -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
      -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER -e KAFKA_LISTENERS=PLAINTEXT://:19092,CONTROLLER://:9093 \
      -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://127.0.0.1:19092 -e KAFKA_NUM_PARTITIONS=3 \
      -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT \
      -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 -e KAFKA_HEAP_OPTS="-Xms256m -Xmx384m" apache/kafka:4.4.0 > /dev/null
    stop+=("docker stop prahari-bench-kafka")
    export PRAHARI_KAFKA_SERVERS=127.0.0.1:19092
    prepare_server
    admin() {
      curl -fsS -o /dev/null -H "X-Api-Key: $PRAHARI_API_KEY" -H "Content-Type: application/json" \
        "http://127.0.0.1:18080/api/v1/$1" -d "$2"
    }
    admin rules '{"id": "BENCH_FAILED", "checkpoint": "PAYMENT", "action": "REVIEW", "condition": "failed_count(user, 1h) >= 1", "description": "benchmark"}'
    admin rules/BENCH_FAILED/mode '{"mode": "SHADOW", "reason": "benchmark"}'
    admin rules/BENCH_FAILED/mode '{"mode": "LIVE", "reason": "benchmark", "skipBackfill": true}'
    admin rule-sets '{}'
    again=nothing_kept
    nothing_kept() { rm -f "$temp/outcomes.csv"; }
    for run in $(seq "${RUNS:-3}"); do
      rm -f "$temp/outcomes.csv"
      quiet "$java" -Xmx500m "${usual[@]}" io.github.airajena.prahari.bench.OutcomeBenchmark --run "$run" \
        --target 127.0.0.1:19090 --kafka 127.0.0.1:19092 --metrics http://127.0.0.1:18080/actuator/prometheus \
        --rates "${RATES:-100 1000 5000}" --seconds "$measured" --out "$temp/outcomes.csv"
      [ -f "$out/outcomes.csv" ] || head -1 "$temp/outcomes.csv" > "$out/outcomes.csv"
      tail -n +2 "$temp/outcomes.csv" >> "$out/outcomes.csv"
    done
    "$java" io.github.airajena.prahari.bench.OutcomeBenchmark --summary "$out/outcomes.csv"
    ;;
  *)
    echo "unknown experiment: $experiment" >&2
    rmdir "$out/raw" && rm "$out/env.txt" && rmdir "$out"
    exit 1
    ;;
esac

cat > "$out/reproduce.sh" << END
#!/usr/bin/env bash
# From the root of the repository, with JAVA_HOME set to a JDK 25:
RUNS=${RUNS:-} RATES="${RATES:-}" WARM_UP=$warm_up SECONDS_MEASURED=$measured prahari-bench/scripts/run.sh $experiment
END
rmdir "$out/raw" 2> /dev/null || true
[ ! -f "$out/runs.csv" ] || "$java" io.github.airajena.prahari.bench.Report "$out"
echo "done: $out"
