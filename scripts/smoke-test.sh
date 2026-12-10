#!/usr/bin/env bash
# Buys, pays and reports through the running demo, the way a client would. Needs curl, and jq or Docker.
#   scripts/smoke-test.sh [base URL]     default: http://localhost:$APP_PORT, from .env if it is there, else 8080
set -euo pipefail
# Git Bash on Windows has no jq: borrow it from a container (slower, but nothing to install)
command -v jq >/dev/null || jq() { docker run --rm -i ghcr.io/jqlang/jq:1.8.1@sha256:4f34c6d23f4b1372ac789752cc955dc67c2ae177eb1b5860b75cdc5091ce6f91 "$@"; }
port=$(sed -n 's/^APP_PORT=//p' .env 2>/dev/null | tr -d '\r' || true)
API="${1:-http://localhost:${port:-8080}}/api/v1"

token() {
  curl -fsS "$API/auth/token" -H 'Content-Type: application/json' -d "{\"email\":\"$1\",\"password\":\"demo1234\"}" | jq -r .accessToken
}
fail() { echo "FAILED: $1" >&2; exit 1; }

customer="Authorization: Bearer $(token ana@example.com)"
admin="Authorization: Bearer $(token admin@example.com)"

today=$(date -u +%F)
tomorrow=$(jq -rn 'now + 86400 | strftime("%Y-%m-%d")')
# Up to tomorrow, so that midnight cannot fall between the two readings
units() { curl -fsS "$API/reports/sales?from=$today&to=$tomorrow" -H "$admin" | jq '[.days[].units] | add // 0'; }
before=$(units)

product=$(curl -fsS "$API/products" | jq '[.items[] | select(.stock > 10)][0].id')
key="smoke-$(date +%s)-$RANDOM"
place() {
  curl -fsS "$API/orders" -H "$customer" -H "Idempotency-Key: $key" -H 'Content-Type: application/json' \
    -d "{\"items\":[{\"productId\":$product,\"quantity\":2}]}"
}
order=$(place)
id=$(jq -r .id <<<"$order")
[ "$(place | jq -r .id)" = "$id" ] || fail "a retry created a second order"
echo "ok  order placed once: $id"

webhook=$(curl -fsS "$API/demo/webhook?orderId=$id&amount=$(jq -r .total <<<"$order")" -H "$admin")
pay() {
  curl -fsS "$API/webhooks/payments" -H 'Content-Type: application/json' \
    -H "X-Signature: $(jq -r .signature <<<"$webhook")" -d "$(jq -r .body <<<"$webhook")" | jq -r .result
}
[ "$(pay)" = APPLIED ] || fail "payment was not applied"
[ "$(pay)" = DUPLICATE ] || fail "a repeated webhook was not recognised"
echo "ok  payment applied once"

from=${today}T00:00:00Z
to=${tomorrow}T00:00:00Z
curl -fsS "$API/demo/settlement.csv?from=$from&to=$to" -H "$admin" |
  curl -fsS "$API/reconciliations?from=$from&to=$to" -H "$admin" -H 'Content-Type: text/csv' --data-binary @- |
  jq -e '.discrepancies | any(.kind == "MISSING_PAYMENT")' >/dev/null || fail "reconciliation missed the planted problem"
echo "ok  reconciliation found the planted problem"

for _ in $(seq 60); do
  [ "$(units)" = $((before + 2)) ] && { echo "ok  sale reached the report through Kafka"; exit 0; }
  sleep 1
done
fail "the sale never reached the report"
