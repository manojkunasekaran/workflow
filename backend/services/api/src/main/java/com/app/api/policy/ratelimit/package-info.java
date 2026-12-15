/**
 * Policy-layer rate limiting and credential-login lockout.
 *
 * <h2>Credential login contract (future password or PIN login)</h2>
 * <p>No controller uses {@link com.app.api.policy.ratelimit.LoginAttemptTracker} yet. A credential login added later
 * must follow these rules, which apply to the AGENTS.md security standards:
 * <ul>
 *   <li><b>Check the lock first.</b> If {@code isLocked(identifier)} is true, do not verify the password. Return the
 *       same generic failure as a wrong password, with the same status and timing where practical.</li>
 *   <li><b>Generic errors only.</b> Unknown account, wrong password and locked account all return one response body
 *       and status. Do not reveal whether the account exists or is locked. Record the failure in every case, including
 *       an unknown account, so timing and lockout behave the same.</li>
 *   <li><b>Lock by identifier and rate limit by IP.</b> The tracker limits each account across all IPs. The
 *       {@code sign-in} policy in {@link com.app.api.policy.ratelimit.RateLimitProperties} limits each IP across all
 *       accounts. Both layers are required, because a per-account lock alone lets an attacker lock out a real user.</li>
 *   <li><b>Normalise and protect the identifier.</b> The tracker trims and lower-cases the identifier. Do not store or
 *       log the raw value outside that. Never log the identifier, password, cookie or authorization header.</li>
 *   <li><b>Success clears state.</b> Call {@code recordSuccess(identifier)} only after the credential and any second
 *       factor are verified, and issue a new session ID at the same time (session fixation).</li>
 *   <li><b>Shared state for several instances.</b> {@code InMemoryLoginAttemptTracker} is per instance. Multi-instance
 *       deployments need a shared implementation of the same interface.</li>
 *   <li><b>Flooding.</b> The cache is bounded by {@code workflow.auth.lockout.max-tracked-identifiers}. Under a flood, old
 *       locks can be evicted, which is why the per-IP limit above must stay on.</li>
 * </ul>
 */
package com.app.api.policy.ratelimit;
