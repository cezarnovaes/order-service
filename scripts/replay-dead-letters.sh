#!/usr/bin/env bash
# Sends the events on the dead-letter topic through the sales report again, once the reason they failed is fixed.
# Safe to run twice: the consumer drops an event it has already counted (processed_events, kept 30 days, as long as
# the dead-letter topic keeps them). Each run sends only what arrived since the last one: the consumer group below
# moves past an event only after it was sent, so a run that dies halfway sends the rest next time.
#   scripts/replay-dead-letters.sh            against the Docker Compose stack in this folder
set -euo pipefail
export MSYS_NO_PATHCONV=1 # Git Bash would otherwise rewrite /opt/kafka/... into a Windows path
topic=orders.events
group=dead-letter-replay
kafka() { docker compose exec -T kafka "$@"; }

# Partition, offset, key and value, one event per line; reading does not move the group
letters=$(kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:19092 --topic "$topic-dlt" \
  --group "$group" --from-beginning --timeout-ms 10000 --command-property enable.auto.commit=false \
  --formatter-property print.partition=true --formatter-property print.offset=true \
  --formatter-property print.key=true --formatter-property key.separator=$'\t' --formatter-property null.literal='<null>' \
  2>/dev/null || true)
if [ -z "$letters" ]; then
  echo "No dead letters to replay"
  exit 0
fi
# Same key (the order id), so each event lands on its order's partition, behind that order's earlier events.
# --sync waits for each one: without it the producer exits 0 even when Kafka refuses every event.
printf '%s\n' "$letters" | cut -f3- | kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:19092 \
  --topic "$topic" --sync --command-property acks=all --reader-property parse.key=true --reader-property key.separator=$'\t' \
  --reader-property null.marker='<null>' # a message without a key goes back without one
# Sent: now move the group past them, partition by partition
printf '%s\n' "$letters" | awk -F'\t' '{ p = substr($1, 11); o = substr($2, 8) + 1; if (o > next_of[p]) next_of[p] = o }
  END { for (p in next_of) print p, next_of[p] }' | while read -r partition offset; do
  kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka:19092 --group "$group" \
    --topic "$topic-dlt:$partition" --reset-offsets --to-offset "$offset" --execute </dev/null >/dev/null # stdin is the loop's list
done
echo "Replayed $(printf '%s\n' "$letters" | wc -l) event(s) to $topic"
