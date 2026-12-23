#!/usr/bin/env bash
# One command for the v0.5 demo. It builds, then starts DEALER's database and both DECK servers (stub + Nebius). Next,
# it starts DEALER and the DEALER UI, and runs the scenario. Then it keeps everything running for questions. Ctrl-C
# stops it all. Every service runs with the demo's settings in demo/, whose keys are published (README.md).
set -euo pipefail
cd "$(dirname "$0")"

if [ -z "${NEBIUS_API_KEY:-}" ]; then
  echo "Set NEBIUS_API_KEY first. DEALER holds it and forwards it to the Nebius DECK server (D104). Never commit it." >&2
  exit 1
fi
if [ -z "${DEALER_DB_PASSWORD:-}" ]; then
  echo "Set DEALER_DB_PASSWORD first: the password of DEALER's database (compose.yaml). Never commit it." >&2
  exit 1
fi
if [ -z "${DECK_DB_PASSWORD:-}" ]; then
  echo "Set DECK_DB_PASSWORD first: the password of the DECK servers' databases (compose.yaml). Never commit it." >&2
  exit 1
fi
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if ! "$JAVA" -version 2>&1 | grep -q -E 'version "(2[1-9]|[3-9][0-9])'; then
  echo "Java 21 or newer is required (set JAVA_HOME)." >&2
  exit 1
fi

mkdir -p demo-logs
: > demo-logs/pids
cleanup() { kill $(cat demo-logs/pids) 2>/dev/null || true; pkill -f DealerUiApplication 2>/dev/null || true; docker compose stop dealer-db deck-stub-db deck-openai-db >/dev/null 2>&1 || true; }
trap cleanup EXIT INT TERM
start() { local name=$1; shift; "$@" > "demo-logs/$name.log" 2>&1 & echo $! >> demo-logs/pids; }
wait_for() { for _ in $(seq 1 120); do curl -sf -o /dev/null "$1" && return 0; sleep 1; done; echo "Timed out waiting for $1" >&2; exit 1; }

echo "Building..."
./gradlew -q :deck-stub:bootJar :deck-openai:bootJar :dealer:bootJar
docker compose up -d --wait dealer-db deck-stub-db deck-openai-db
# each service's demo settings, which stay out of its jar. The path is absolute: bootRun runs in the module's directory
demo_settings() { echo "--spring.config.additional-location=file:$PWD/demo/$1.yml"; }
start deck-stub "$JAVA" -jar deck-stub/build/libs/deck-stub.jar "$(demo_settings deck-stub)" \
  --deck.time-factor="${TIME_FACTOR:-0.5}"
# the Nebius server's settings come from a deployment migration, as an installation's do
DECK_DEPLOYMENTMIGRATIONS_LOCATIONS=filesystem:deck-openai/deployment-example \
  start deck-nebius "$JAVA" -jar deck-openai/build/libs/deck-openai.jar "$(demo_settings deck-openai)"
start dealer "$JAVA" -jar dealer/build/libs/dealer.jar "$(demo_settings dealer)"
start dealer-ui ./gradlew -q :dealer-ui:bootRun --args="$(demo_settings dealer-ui)"
wait_for http://localhost:8081/actuator/health
wait_for http://localhost:8082/actuator/health
wait_for http://localhost:8080/actuator/health
wait_for http://localhost:8090/

cat <<'INFO'

  DEALER UI ............ http://localhost:8090
  DEALER Swagger UI .... http://localhost:8080/swagger-ui.html
  DECK stub Swagger .... http://localhost:8081/swagger-ui.html
  DECK Nebius Swagger .. http://localhost:8082/swagger-ui.html
  Logs ................. demo-logs/

INFO
if [ -z "${DEMO_NO_PROMPT:-}" ]; then
  read -r -p "Open the DEALER UI, then press Enter to start the scenario... "
fi
./scripts/scenario.sh
echo
echo "The services keep running for questions. Press Ctrl-C to stop."
wait
