#!/bin/bash
set -u
D=$1; URL=$2; PORT=$3; PG=${4:-}
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
B=http://127.0.0.1:$PORT/api/v1
PG_CONTAINER=${PG_CONTAINER:-ft-verify-pg}
PGB="docker exec $PG_CONTAINER psql -XqAt -U perf -d ledger"
rm -rf $D && mkdir -p $D
cd "$ROOT"
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" "$ROOT/target/debug/ft-server" > $D/s.log 2>&1 &
SRV=$!
for i in $(seq 1 40); do curl -s $B/ledger/version >/dev/null 2>&1 && break; sleep 0.5; done

reg() { curl -s -X POST $B/auth/register -H 'content-type: application/json' -d "{\"email\":\"$1\",\"password\":\"password-123456\"}"; }
T1=$(reg "owner$PORT@example.com" | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
T2=$(reg "guest$PORT@example.com" | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
W=$(curl -s -X POST $B/auth/workspaces -H "authorization: Bearer $T1" -H 'content-type: application/json' -d '{"name":"MB"}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')
curl -s -X POST "$B/auth/workspaces/$W/select" -H "authorization: Bearer $T1" >/dev/null
GUEST=$(curl -s $B/auth/session -H "authorization: Bearer $T2" | python3 -c 'import json,sys;print(json.load(sys.stdin)["user"]["id"])')
echo "ws=$W guest=$GUEST"
echo "members: $(curl -s "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1")"

printf '{"email":"guest%s@example.com","role":"editor"}' "$PORT" > $D/m1.json
echo "add member: $(curl -s -X POST "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1" -H 'content-type: application/json' --data-binary @$D/m1.json)"
printf '{"email":"nobody%s@example.com"}' "$PORT" > $D/m2.json
echo "add missing: $(curl -s -X POST "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1" -H 'content-type: application/json' --data-binary @$D/m2.json)"
printf '{"role":"editor","ttl_seconds":600}' > $D/i1.json
INV=$(curl -s -X POST "$B/auth/workspaces/$W/invitations" -H "authorization: Bearer $T1" -H 'content-type: application/json' --data-binary @$D/i1.json)
echo "invite: $(echo "$INV" | head -c 220)"
TOKEN=$(echo "$INV" | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
echo "invite bad role: $(curl -s -X POST "$B/auth/workspaces/$W/invitations" -H "authorization: Bearer $T1" -H 'content-type: application/json' -d '{"role":"admin"}')"
echo "accept by guest: $(curl -s -X POST "$B/auth/invitations/$TOKEN/accept" -H "authorization: Bearer $T2")"
echo "accept twice: $(curl -s -X POST "$B/auth/invitations/$TOKEN/accept" -H "authorization: Bearer $T2")"
echo "accept unknown: $(curl -s -X POST "$B/auth/invitations/bogus-token/accept" -H "authorization: Bearer $T2")"
OWNER=$(curl -s $B/auth/session -H "authorization: Bearer $T1" | python3 -c 'import json,sys;print(json.load(sys.stdin)["user"]["id"])')
echo "self removal: $(curl -s -X DELETE "$B/auth/workspaces/$W/members/$OWNER" -H "authorization: Bearer $T1")"
echo "remove guest: $(curl -s -X DELETE "$B/auth/workspaces/$W/members/$GUEST" -H "authorization: Bearer $T1")"
echo "remove again: $(curl -s -X DELETE "$B/auth/workspaces/$W/members/$GUEST" -H "authorization: Bearer $T1")"
echo "members now: $(curl -s "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1")"

if [ -n "$PG" ]; then
  echo "invitations: $($PGB -c "select role||'|'||(accepted_at is not null)||'|'||length(token_digest) from workspace_invitations order by id" | tr '\n' ' ')"
else
  echo "invitations: $(sqlite3 $D/l.db "select role||'|'||(accepted_at is not null)||'|'||length(token_digest) from workspace_invitations order by id" | tr '\n' ' ')"
fi
echo "storage errors: $(grep -c 'storage error' $D/s.log)"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit 0
