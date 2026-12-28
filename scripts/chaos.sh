#!/usr/bin/env bash
# Chaos controller for the docker-compose cluster (deploy/docker-compose.yml).
# Breaks links through the proxy host's HTTP API and kill -9s / restarts node containers,
# using a seeded RNG so a run's fault plan is repeatable:  scripts/chaos.sh [seconds] [seed]
set -euo pipefail
SECONDS_TOTAL=${1:-60}
RANDOM=${2:-1}
COMPOSE="docker compose -f deploy/docker-compose.yml"
PROXY=http://localhost:9000
end=$((SECONDS + SECONDS_TOTAL))
killed=""
while [ $SECONDS -lt $end ]; do
  sleep "0.$((RANDOM % 9 + 1))"
  node=$((RANDOM % 3 + 1))
  case $((RANDOM % 4)) in
    0) echo "partition node $node"; curl -fsS "$PROXY/partition?node=$node&on=true" >/dev/null ;;
    1) if [ -z "$killed" ]; then echo "kill -9 node$node"; $COMPOSE kill -s SIGKILL "node$node" >/dev/null; killed=$node; fi ;;
    2) echo "lossy links"; curl -fsS "$PROXY/lossy?p=0.$((RANDOM % 2))$((RANDOM % 9))&delay=$((RANDOM % 15))" >/dev/null ;;
    3) echo "heal"; curl -fsS "$PROXY/heal" >/dev/null
       if [ -n "$killed" ]; then $COMPOSE start "node$killed" >/dev/null; killed=""; fi ;;
  esac
done
echo "final heal"; curl -fsS "$PROXY/heal" >/dev/null
if [ -n "$killed" ]; then $COMPOSE start "node$killed" >/dev/null; fi
