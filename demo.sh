#!/usr/bin/env bash
# Full demo flow against the two services running with the demo profile:
#   create merchant -> drop template (发券) -> create user ->
#   inventory -> claim (领券) -> my passes -> redeem (核销) ->
#   redeem again (must fail) -> used passes.
# Usage: ./demo.sh   (services must already be up on :9527/:9528)
set -u
M=http://localhost:9527
P=http://localhost:9528
TOKEN='token: imooc-passbook-merchants'
JSON='Content-Type: application/json'
TITLE='Demo Coffee 20% Off'

echo '== 1. create merchant =='
curl -s -X POST $M/merchants/create -H "$JSON" -H "$TOKEN" \
  -d '{"name":"Demo Coffee","logoUrl":"https://example.com/logo.png","businessLicenseUrl":"https://example.com/license.png","phone":"555-0100","address":"Chicago, IL"}'
echo

# Template validity window: yesterday .. +30 days, epoch millis.
# (macOS date and GNU date both handled.)
if date -v-1d +%s >/dev/null 2>&1; then
  START=$(( $(date -v-1d +%s) * 1000 )); END=$(( $(date -v+30d +%s) * 1000 ))
else
  START=$(( $(date -d yesterday +%s) * 1000 )); END=$(( $(date -d '+30 days' +%s) * 1000 ))
fi
TEMPLATE="{\"id\":1,\"title\":\"$TITLE\",\"summary\":\"20% off any drink\",\"desc\":\"Demo coupon\",\"limit\":100,\"hasToken\":false,\"background\":1,\"start\":$START,\"end\":$END}"

echo '== 2. drop coupon template (发券) =='
curl -s -X POST $M/merchants/drop -H "$JSON" -H "$TOKEN" -d "$TEMPLATE"
echo

echo '== 3. create user =='
USER_JSON=$(curl -s -X POST $P/passbook/createuser -H "$JSON" \
  -d '{"baseInfo":{"name":"Alex","age":25,"sex":"M"},"otherInfo":{"phone":"555-0101","address":"Chicago, IL"}}')
echo "$USER_JSON"
USER_ID=$(echo "$USER_JSON" | sed -n 's/.*"id":\([0-9]*\).*/\1/p' | head -1)
echo "userId=$USER_ID"

echo '== 4. inventory (available templates) =='
curl -s "$P/passbook/inventoryinfo?userId=$USER_ID"
echo

echo '== 5. claim template (领券) =='
curl -s -X POST $P/passbook/gainpasstemplate -H "$JSON" \
  -d "{\"userId\":$USER_ID,\"passTemplate\":$TEMPLATE}"
echo

echo '== 6. my passes =='
curl -s "$P/passbook/userpassinfo?userId=$USER_ID"
echo

# templateId is the pass-template row key: md5("<merchantId>_<title>")
if command -v md5 >/dev/null 2>&1; then
  TEMPLATE_ID=$(printf '1_%s' "$TITLE" | md5)
else
  TEMPLATE_ID=$(printf '1_%s' "$TITLE" | md5sum | cut -d' ' -f1)
fi
echo "templateId=$TEMPLATE_ID"

echo '== 7. redeem (核销) =='
curl -s -X POST $P/passbook/userusepass -H "$JSON" \
  -d "{\"userId\":$USER_ID,\"templateId\":\"$TEMPLATE_ID\"}"
echo

echo '== 8. redeem again (must fail: errorCode -1) =='
curl -s -X POST $P/passbook/userusepass -H "$JSON" \
  -d "{\"userId\":$USER_ID,\"templateId\":\"$TEMPLATE_ID\"}"
echo

echo '== 9. used passes =='
curl -s "$P/passbook/userusedpassinfo?userId=$USER_ID"
echo
