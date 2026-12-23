# Rate limiting

## Three layers
1. **Edge (Nginx, `deploy/nginx/default.conf`).** Coarse per-IP `limit_req` zones on `/rest/`, connection limit, sets `X-Real-IP`.
2. **Policy (`com.app.api.policy.ratelimit`).** Bucket4j buckets in a bounded Caffeine cache. Runs before the session filter and answers 429.
3. **Business.** Per-organization and per-workflow quotas. Not implemented yet.

## Policies
Every non-skipped request first consumes `ip-global`, then the first matching path policy (first match wins).
`ip-global` caps each client IP across all paths, so rotating session cookies or webhook ids cannot bypass the path limits.

| Policy | Paths | Key | Capacity / refill per minute |
|---|---|---|---|
| `ip-global` | every path | client IP only | 3000 / 3000 |
| `sign-in` | `/auth/demo/sign-in`, `/auth/sign-in`, `/auth/callback` | client IP | 10 / 10 |
| `webhook` | `/webhook-events/**`, `/webhooks/**` | client IP + first segment after prefix | 240 / 120 |
| `api` | `/**` | hashed `workflow` cookie, else `ip:<IP>` | 600 / 600 |

Paths are matched after `/rest` is stripped. OPTIONS and `/actuator` are not limited. A 429 from any policy carries
`Retry-After` (at least 1 s) and an RFC 9457 `application/problem+json` body.

## Configuration keys (defaults)
- `workflow.ratelimit.enabled` = `true`; `client-ip-header` = `X-Real-IP`; `session-cookie-name` = `workflow`
- `workflow.ratelimit.max-tracked-keys` = `100000`; `idle-eviction` = `30m`
- `workflow.ratelimit.ip-global-enabled` = `true`
- `workflow.ratelimit.ip-global.capacity` = `3000`; `refill-tokens` = `3000`; `refill-period` = `1m`
  (name is fixed to `ip-global`; key type and path patterns are ignored because the key is always the client IP)
- `workflow.ratelimit.policies[n]` = the three path rows above (replaces the whole default list; `ip-global` is separate)
- `workflow.auth.lockout.max-failures` = `5`; `base-lock-duration` = `15m`
- `workflow.auth.lockout.max-lock-duration` = `24h`; `max-tracked-identifiers` = `100000`

Clients behind one shared NAT address share the `ip-global` budget. Raise `ip-global.capacity` for such networks.

## Trusting X-Real-IP
Nginx overwrites `X-Real-IP` with `$remote_addr`, so the header is trusted only through Nginx. The API port is not
published in `docker-compose.yml` (checked). Never publish it while the header is trusted, or clients can spoof
their address and defeat the per-IP limits.

## Distributed limiting and per-organization overrides (future)
For several instances, add a `RateLimiter` backed by a Bucket4j Redis proxy manager (version pinned after an advisory
check) in `RateLimitConfig`; the filter and resolver do not change. `LoginAttemptTracker` needs the same swap.
Per-organization limits go in a `RateLimitPolicyResolver` that falls back to `PropertiesRateLimitPolicyResolver`.

## Client IP trust (M-3)

`ClientIpResolver` takes the client address from `X-Real-IP` (`workflow.ratelimit.client-ip-header`) without checking
who sent it. This is safe only because Nginx overwrites `X-Real-IP` with `$remote_addr` on every request and the API
port is never published. The production compose template publishes only Nginx, and the dev compose binds the API to
127.0.0.1. Do not publish port 8080 or put any other proxy in front of the API without reviewing this header. If the
API ever becomes directly reachable, clients can spoof their address and bypass the per-IP limits. The long-term fix
is Spring's `server.forward-headers-strategy` with a trusted-proxy list.
