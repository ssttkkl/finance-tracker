#!/bin/bash
source "$(dirname "$0")/smoke.sh"

reg() { curl -fsS -X POST $B/auth/register -H 'content-type: application/json' -d "{\"email\":\"$1\",\"password\":\"password-123456\"}"; }
T1=$(reg "owner$PORT@example.com" | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
T2=$(reg "guest$PORT@example.com" | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
W=$(curl -fsS -X POST $B/auth/workspaces -H "authorization: Bearer $T1" -H 'content-type: application/json' -d '{"name":"MB"}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')
curl -fsS -X POST "$B/auth/workspaces/$W/select" -H "authorization: Bearer $T1" >/dev/null
GUEST=$(curl -fsS $B/auth/session -H "authorization: Bearer $T2" | python3 -c 'import json,sys;print(json.load(sys.stdin)["user"]["id"])')
curl -fsS "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1" >/dev/null

printf '{"email":"guest%s@example.com","role":"editor"}' "$PORT" > "$D/m1.json"
curl -fsS -X POST "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1" -H 'content-type: application/json' --data-binary @"$D/m1.json" >/dev/null
printf '{"email":"nobody%s@example.com"}' "$PORT" > "$D/m2.json"
curl -sS -X POST "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1" -H 'content-type: application/json' --data-binary @"$D/m2.json" | expect_error payload_invalid
printf '{"role":"editor","ttl_seconds":600}' > "$D/i1.json"
INV=$(curl -fsS -X POST "$B/auth/workspaces/$W/invitations" -H "authorization: Bearer $T1" -H 'content-type: application/json' --data-binary @"$D/i1.json")
TOKEN=$(echo "$INV" | python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])')
curl -sS -X POST "$B/auth/workspaces/$W/invitations" -H "authorization: Bearer $T1" -H 'content-type: application/json' -d '{"role":"admin"}' | expect_error workspace_invite_role_invalid
curl -fsS -X POST "$B/auth/invitations/$TOKEN/accept" -H "authorization: Bearer $T2" >/dev/null
curl -sS -X POST "$B/auth/invitations/$TOKEN/accept" -H "authorization: Bearer $T2" | expect_error invitation_already_accepted
curl -sS -X POST "$B/auth/invitations/bogus-token/accept" -H "authorization: Bearer $T2" | expect_error invitation_not_found
OWNER=$(curl -fsS $B/auth/session -H "authorization: Bearer $T1" | python3 -c 'import json,sys;print(json.load(sys.stdin)["user"]["id"])')
curl -sS -X DELETE "$B/auth/workspaces/$W/members/$OWNER" -H "authorization: Bearer $T1" | expect_error workspace_self_removal
curl -fsS -X DELETE "$B/auth/workspaces/$W/members/$GUEST" -H "authorization: Bearer $T1" >/dev/null
curl -sS -X DELETE "$B/auth/workspaces/$W/members/$GUEST" -H "authorization: Bearer $T1" | expect_error workspace_member_not_found
curl -fsS "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T1" >/dev/null

expect_rows "select role,length(token_digest) from workspace_invitations where accepted_at is not null" 'editor|64'
expect_rows "select count(*) from workspace_memberships" 1
