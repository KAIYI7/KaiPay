#!/bin/sh
# Uses the demo as a visitor does, inside the web container and through the same rules, before the site opens.
set -eu
site=http://127.0.0.1:8081
dir=$(mktemp -d); body=$dir/body
trap 'rm -rf "$dir"' EXIT
# visitor <number>: with cookies and an address of their own. The addresses exist only in documentation.
visitor() { jar=$dir/jar$1; address=192.0.2.$1; }
visitor 1
fail() { echo "Test visitor: $1" >&2; exit 1; }
# request <expected status> <method> <path> [curl options]: the answer is in $body
request() {
  expected=$1; method=$2; path=$3; shift 3
  status=$(curl -s -m 20 -o "$body" -w '%{http_code}' -b "$jar" -c "$jar" -X "$method" -H "CF-Connecting-IP: $address" "$@" "$site$path") || status="no answer"
  [ "$status" = "$expected" ] || fail "$method $path gave $status instead of $expected"
}
value() { grep -o "\"$1\":\"[^\"]*\"" "$body" | sed -n "${2:-1}p" | cut -d'"' -f4; }
token() { request 200 GET /v1/auth/csrf; csrf=$(value token); }
post() { # post <expected status> <path> <key> <json>
  request "$1" POST "$2" -H "X-CSRF-TOKEN: $csrf" -H "Origin: $ORIGIN" -H "Idempotency-Key: $3" -H "X-Merchant-Id: $merchant" \
    -H 'Content-Type: application/json' -d "$4"
}
wait_for() { # wait_for <status>
  for _ in $(seq 60); do
    request 200 GET "/v1/payments/$payment" -H "X-Merchant-Id: $merchant"
    [ "$(value status)" = "$1" ] && return
    sleep 1
  done
  fail "the payment is $(value status) instead of $1"
}

request 200 GET /
grep -q '<div id="root">' "$body" || fail "the page is missing"
request 401 GET /v1/auth/me
token
merchant=none
# Closed for everybody, whatever accounts exist: in nginx, and in KaiPay itself if nginx ever let them through
for site in http://172.31.241.3:8080 "$site"; do
  for path in /v1/auth/login /v1/auth/accept-invitation /v1/onboarding/applications /v1/admin/invitations; do post 403 "$path" none '{}'; done
  request 403 GET /v1/events/outbox
  request 403 DELETE /v1/payments
done

# KaiPay must count the address that nginx names. If it counted nginx itself, all visitors together would get three
# sandboxes, and the fourth of these visitors would be refused.
for n in 2 3 4 1; do visitor $n; token; post 204 /v1/demo/start none ''; done
for n in 2 3 4; do visitor $n; token; post 204 /v1/auth/logout none ''; done
visitor 1
token
request 200 GET /v1/auth/me
# In this order: the user, then the merchant with its customer
merchant=$(value id 2); customer=$(value id 3)
[ -n "$merchant" ] && [ -n "$customer" ] || fail "the sandbox has no merchant or customer"

post 201 /v1/payments test-visitor-pay "{\"amountCents\":5000,\"currency\":\"MYR\",\"customerId\":\"$customer\"}"
payment=$(value id)
wait_for AUTHORIZED
post 200 "/v1/payments/$payment/capture" test-visitor-capture ''
wait_for CAPTURED
post 201 "/v1/payments/$payment/refunds" test-visitor-refund '{"amountCents":5000}'
wait_for REFUNDED
request 200 GET /v1/ledger/journals -H "X-Merchant-Id: $merchant"
grep -q "$payment" "$body" || fail "the ledger has no entry for the payment"
post 204 /v1/auth/logout none ''
echo "Test visitor: paid, captured, refunded and left"
