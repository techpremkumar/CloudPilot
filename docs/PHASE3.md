# Phase 3: Security foundation

## Decisions (ADR-style)
- **JWT via Spring Security's OAuth2 resource server (HS256).** No hand-written token parsing. Secret from env, minimum 32 chars, app fails to start otherwise. Move to asymmetric keys if tokens are ever verified by other services.
- **Short-lived access tokens (15 min), no refresh tokens yet.** Add rotation in a later phase if needed.
- **Roles in a `roles` claim**, mapped to `ROLE_*`. Method-level checks with `@PreAuthorize`.
- **BCrypt cost 12.** Password minimum 12 characters.
- **Same 401 for unknown user, wrong password, disabled user.** Lockout after 5 failures per 15 min (in-memory, single instance; trade-off: an attacker can lock a known email).
- **Audit log is append-only and hash-chained.** DB trigger blocks UPDATE/DELETE. Each row stores `prev_hash` and `hash` (SHA-256 over length-prefixed fields). Writers are serialized with a Postgres advisory lock. `GET /api/audit/verify` recomputes the chain.
- **Limits:** a DB superuser can still disable the trigger and rewrite the whole chain consistently. Mitigation planned later: periodic export of the latest hash to external immutable storage (for example S3 Object Lock).
- **Audit details are string-only** so canonical JSON survives the jsonb round trip.

## API
| Method | Path | Access |
|---|---|---|
| POST | /api/auth/login | public |
| GET | /api/me | any authenticated |
| POST | /api/admin/users | ADMIN |
| GET | /api/audit, /api/audit/verify | AUDITOR, ADMIN |
| GET | /actuator/health | public |

## Abuse cases covered by tests
Missing token, forged signature, expired token, privilege escalation by a VIEWER, weak password, unknown role, brute-force lockout, audit tampering detection.

## Manual check
```bash
openssl rand -base64 48        # put into JWT_SECRET
./scripts/run-dev.sh
curl -s -X POST localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin@example.com","password":"<your bootstrap password>"}'
curl -s localhost:8080/api/me -H "Authorization: Bearer <token>"
curl -s localhost:8080/api/audit/verify -H "Authorization: Bearer <token>"
```
