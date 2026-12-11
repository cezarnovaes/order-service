#!/usr/bin/env bash
# Sends the events on the dead-letter topic through the sales report again, once the reason they failed is fixed.
# Safe to run twice: the consumer drops an event it has already counted (processed_events, kept 30 days, as long as
# the dead-letter topic keeps them). Each run sends only what arrived since the last one (consumer group below).
#   scripts/replay-dead-letters.sh            against the Docker Compose stack in this folder
set -euo pipefail
export MSYS_NO_PATHCONV=1 # Git Bash would otherwise rewrite /opt/kafka/... into a Windows path
topic=orders.events
kafka() { docker compose exec -T kafka "$@"; }

letters=$(kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:19092 --topic "$topic-dlt" \
  --group dead-letter-replay --from-beginning --timeout-ms 10000 \
  --formatter-property print.key=true --formatter-property key.separator=$'\t' 2>/dev/null || true)
if [ -z "$letters" ]; then
  echo "No dead letters to replay"
  exit 0
fi
# Same key (the order id), so each event lands on its order's partition, behind that order's earlier events
printf '%s\n' "$letters" | kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:19092 --topic "$topic" \
  --reader-property parse.key=true --reader-property key.separator=$'\t'
echo "Replayed $(printf '%s\n' "$letters" | wc -l) event(s) to $topic"
