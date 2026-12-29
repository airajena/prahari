#!/usr/bin/env bash
# Runs one experiment of the benchmark plan (docs/09) and writes its result folder.
#
#   prahari-bench/scripts/run.sh <experiment> [result folder]
#
# Experiments: engine grpc redis locks queues gc shards publish commit pairs recovery backtest
# Every run is a new JVM. Configurations take turns, so that a laptop getting warm hits all of them alike.
#
# JAVA_HOME must be a JDK 25. redis, grpc and backtest need Docker for throwaway containers, about 1 GB of memory for it.
# Shorter or longer: RUNS=3 SECONDS_MEASURED=12 WARM_UP=8. Only some rates: RATES="1000 5000".
set -euo pipefail
cd "$(dirname "$0")/../.."

experiment=${1:?which experiment? See the top of this script}
out=${2:-prahari-bench/results/$(date +%F)-$experiment}
warm_up=${WARM_UP:-8}
measured=${SECONDS_MEASURED:-12}
java=$JAVA_HOME/bin/java
lib="prahari-bench/build/install/prahari-bench/lib/*"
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
  [ -d "$day" ] || "$java" -Xmx1300m -cp "$lib" io.github.airajena.prahari.bench.RecoveryBenchmark 0 "$day"
}

# one <run> <config> <rate> [load benchmark options, then -- and JVM flags]
one() {
  local run=$1 config=$2 rate=$3 options=() jvm=()
  shift 3
  while [ $# -gt 0 ] && [ "$1" != "--" ]; do options+=("$1"); shift; done
  [ $# -gt 0 ] && shift
  jvm=("$@")
  [ ${#jvm[@]} -gt 0 ] || jvm=("${usual[@]}")
  "$java" "${flags[@]}" "${jvm[@]}" -cp "$lib" io.github.airajena.prahari.bench.LoadBenchmark \
    --out "$out" --experiment "$experiment" --config "$config" --run "$run" --rate "$rate" \
    --warm-up "$warm_up" --seconds "$measured" "${options[@]}" 2> "$temp/errors.txt" \
    || { cat "$temp/errors.txt" >&2; echo "run $run of $config at $rate/s failed" >&2; exit 1; }
}

engine() { one "$1" "$2" "$3" --level engine --recover-from "$day" "${@:4}"; }
counters() { one "$1" "$2" "$3" --level counters "${@:4}"; }

# Redis and the JVM that asks it, both in Linux containers that share one network. On Windows and macOS a JVM outside
# would reach Redis only through Docker's proxy, which costs more time than Redis itself.
start_redis() {
  docker run -d --rm --name prahari-bench-redis redis:8 --save "" > /dev/null
  stop+=("docker stop prahari-bench-redis")
  until docker exec prahari-bench-redis redis-cli ping > /dev/null 2>&1; do sleep 0.3; done
  docker run --rm eclipse-temurin:25-jdk java -version 2>&1 | sed -n 's/^OpenJDK Runtime/runs in Linux containers with: OpenJDK Runtime/p' >> "$out/env.txt"
}
# in_linux <run> <config> <rate> [load benchmark options]
in_linux() {
  MSYS_NO_PATHCONV=1 docker run --rm --network container:prahari-bench-redis \
    -v "$(host_path prahari-bench/build/install/prahari-bench/lib):/lib-bench:ro" -v "$(host_path "$out"):/out" \
    eclipse-temurin:25-jdk java -Xms600m -Xmx600m -XX:+AlwaysPreTouch "${usual[@]}" -cp "/lib-bench/*" \
    io.github.airajena.prahari.bench.LoadBenchmark --out /out --experiment "$experiment" --config "$2" --run "$1" \
    --rate "$3" --warm-up "$warm_up" --seconds "$measured" --level counters "${@:4}" 2> "$temp/errors.txt" \
    || { tail -20 "$temp/errors.txt" >&2; echo "run $1 of $2 at $3/s failed" >&2; exit 1; }
}
host_path() {
  local path
  path=$(cd "$1" && pwd)
  if command -v cygpath > /dev/null; then cygpath -m "$path"; else echo "$path"; fi
}

# The real server in its own process, with its own Postgres and an empty data folder.
start_server() {
  ./gradlew --no-daemon -q :prahari-server:bootJar :prahari-sim:installDist
  local jar key_text
  jar=$(ls prahari-server/build/libs/*.jar | grep -v plain)
  PRAHARI_DB_PASSWORD=$(head -c 18 /dev/urandom | base64 | tr -d '/+=')
  export PRAHARI_DB_PASSWORD PRAHARI_DB_USER=prahari PRAHARI_DB_URL=jdbc:postgresql://127.0.0.1:15432/prahari
  POSTGRES_PASSWORD=$PRAHARI_DB_PASSWORD docker run -d --rm --name prahari-bench-postgres \
    -e POSTGRES_USER=prahari -e POSTGRES_DB=prahari -e POSTGRES_PASSWORD -p 127.0.0.1:15432:5432 postgres:17 > /dev/null
  stop+=("docker stop prahari-bench-postgres")
  key_text=$(./gradlew --no-daemon -q :prahari-server:generateApiKey --args=bench | tr -d '\r')
  PRAHARI_API_KEY=$(grep -o 'prh_[A-Za-z0-9_-]*' <<< "$key_text")
  PRAHARI_ADMIN_KEYS=$(grep -o 'bench:[0-9a-f]*' <<< "$key_text")
  export PRAHARI_API_KEY PRAHARI_ADMIN_KEYS PRAHARI_ADMIN_PORT=18080 PRAHARI_DECISION_PORT=19090
  export PRAHARI_DATA_DIR=$temp/data PRAHARI_LOG_DIR=$temp/logs PRAHARI_LABELS_DIR=$temp/labels
  mkdir -p "$PRAHARI_LABELS_DIR"
  "$java" "${flags[@]}" "${usual[@]}" -jar "$jar" > "$temp/server.txt" 2>&1 &
  server=$!
  stop=("kill $server; wait $server" "${stop[@]}")
  for _ in $(seq 120); do
    curl -fs http://127.0.0.1:18080/api/v1/health > /dev/null 2>&1 && break
    kill -0 "$server" 2> /dev/null || { tail -20 "$temp/server.txt" >&2; exit 1; }
    sleep 0.5
  done
  java_opts="" prahari-sim/build/install/prahari-sim/bin/prahari-sim rules --admin http://127.0.0.1:18080
}
grpc() {
  one "$1" "$2" "$3" --level grpc --target 127.0.0.1:19090 "${@:4}" -- "${usual[@]}" -Xms600m -Xmx600m
}

case "$experiment" in
  engine)
    day
    for run in $(seq "${RUNS:-5}"); do
      for rate in ${RATES:-1000 5000 10000 20000 40000}; do engine "$run" "6 shards" "$rate"; done
    done
    ;;
  grpc)
    start_server
    for run in $(seq "${RUNS:-5}"); do
      for rate in ${RATES:-1000 5000 10000 15000 20000}; do grpc "$run" "whole server" "$rate"; done
    done
    ;;
  redis)
    start_redis
    for run in $(seq "${RUNS:-5}"); do
      for rate in ${RATES:-1000 5000 10000 20000}; do
        in_linux "$run" "Prahari" "$rate" --store shards
        in_linux "$run" "Redis" "$rate" --store redis --redis redis://127.0.0.1:6379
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
    for run in $(seq "${RUNS:-5}"); do
      "$java" -Xmx3g "${usual[@]}" -cp "$lib" io.github.airajena.prahari.bench.RecoveryBenchmark 58 "$temp/five-million" \
        | tee -a "$out/recovery.txt"
    done
    ;;
  backtest)
    start_server
    now=$(date -u +%FT%TZ)
    WARM_UP=0 grpc 0 "history" 5000 # something to go through
    for run in $(seq "${RUNS:-3}"); do
      grpc "$run" "alone" "${RATES:-5000}"
      (while sleep 0.2; do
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
[ ! -f "$out/runs.csv" ] || "$java" -cp "$lib" io.github.airajena.prahari.bench.Report "$out"
echo "done: $out"
