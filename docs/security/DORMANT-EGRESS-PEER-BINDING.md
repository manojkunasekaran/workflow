# Per-attempt public peer binding: dormant contract and transport integration gate

## Decision and measured dependency evidence

No actual pinned HTTP transport is enabled by this change. Keep the existing
#36 preflight/redirect containment unchanged. It is still subject to DNS
rebinding and is not comprehensive SSRF protection.

On exact dependency-inventory candidate 0a9cdf3f031356888eac05675de40ef8752d2f97
(stacked directly on #36), hosted isolated run 52885211157,
job 163723507205, built the real API/core reactor and printed runtime dependency
trees for both services. Both completed successfully. Maven evidence:
Spring Web 6.1.14, Reactor **Core** 3.6.11, MCP SDK core 2.0.1, gRPC
Netty shaded 1.68.0, and Netty 4.1.114.Final handler/resolver/transport
dependencies are present; Apache HttpClient, OkHttp, Reactor Netty **HTTP**
and a direct maintained HTTP client with configurable remote DNS resolution
are not in these runtime trees. Raw Netty primitives are not a suitable reason
to implement bespoke HTTP framing/redirect/body/TLS handling.

Actual `PollHttpExecutor` uses Spring SimpleClientHttpRequestFactory /
HttpURLConnection. JDK 21 HttpClient.Builder lists proxy, local bind,
redirect and TLS settings, but no per-client remote resolver. A local
socket bind does not select a remote peer. An IP-substituted HTTPS URL can
change the peer name used for TLS identity; a manually set Host header
does not fix this and TLS overrides or trust-all managers are unacceptable.
A process-wide JVM resolver, static hosts map, implicit proxy, or homemade
socket/proxy/TLS implementation would create global tenant/pool races or a
second unmaintained transport. Do not pretend rechecking DNS before connect
eliminates rebinding. This sprint slice therefore implements the pure
strict peer-plan boundary and deterministic tests, not a live transport.

## Pure staged contract and limitations

`PublicPeerPlan` accepts a trusted resolver callback and explicit bounded
URI characters (including ASCII-encoded form), answer count and
monotonically measured plan lifetime. It is not a bean, active route,
HTTP requester, DNS client or implementation of a timeout/cancellation
facility. The resolver must be provided by a separately reviewed network
layer and enforce its own absolute deadline; if it blocks until after the
budget the resulting plan is denied, but this class cannot cancel it.
A new plan is required per actual HTTP attempt, never retained in a
cross-request/tenant cache. No default resolver or transport is supplied.
Tests construct raw numeric InetAddress without DNS/network calls.

The intentionally narrow first contract only accepts an unambiguous
qualified ASCII DNS name, HTTP(S), valid port, no user-info or fragments,
no trailing dots or alternate literal/numeric/single-label identities.
Direct IP literal origins (including bracketed IPv6) require their own
reviewed exact-address/TLS IP identity policy; this does not change the
current #36 literal behavior. Existing private-network opt-in is unavailable
in this plan. Existing OutboundUrlGuard is reused in strict mode; no existing
guard rules/callers modified. Reject even one non-public or missing answer,
no truncation. Additionally reject conservative special-purpose ranges,
including some globally reachable special-use exceptions and retired/translated
prefixes: strict IPv4 deny special-purpose and reserved/class E, strict IPv6
only ordinary 2000::/3 minus protocol/transition/documentation/AS112 and retired
6bone ranges; no scoped IPv6 or mapped IPv6 forms. Basis: current IANA
special-purpose registries (reviewed 2026-12-31); this is intentionally
conservative policy, not a claim that every remaining address is routed on the
public Internet. Static registry coverage can age and does not identify every
provider-private/public-address internal service, DNS64 policy, network NAT
translation or private routes. Enforced platform metadata denial and outbound
network policy remain release gates.

The captured addresses are immutable numeric values without resolver-provided
hostnames, deduplicated only after all answers are validated. Returned arrays
are defensive copies; selection does not re-resolve. Exact original request
URI is retained so a future transport can preserve the actual TLS DNS name
and verify that a redirect/path/query/scheme/host/port change does not reuse
the plan. The resolver adapter may return only the exact verified set for
the authorized host and port; no canonical alias or fallback. A resolved
peer-membership check rejects addresses outside the plan, wrong port,
unresolved socket addresses, alternate scope and expired plan. This check
is defense in depth before any HTTP request data, not a substitute for
preventing the wrong socket from ever opening. No connection/TLS/HTTP
request, response size, public routability, actual DNS-rebind prevention or
production protection is proven by these pure tests.

## Reviewed future maintained-client integration

A direct explicitly selected maintained HTTP client (potentially Apache
HttpClient5 with a DnsResolver bound to an isolated connection manager/attempt,
or an equivalent maintained client) needs a dependency security and
compatibility review before adding it. Do not rely on optional/transitive
dependencies. Apache's DnsResolver API supports overriding address resolution
and separate canonical lookup; that future adapter must fail for all unexpected
hosts/aliases and not delegate canonical resolution to the OS. The runtime
inventory above shows it is currently absent. The following are **acceptance
requirements**, not current code or assurance that any unreviewed version
automatically implements them:

1. At send, build the strict address plan using a bounded/cancellable resolver
   after tenant/credential exact approved destination and scheme/port policy;
   enforce default no-private and independent infrastructure/metadata deny.
   Connect only a socket to one of the exact numeric addresses supplied by
   the plan. Do not alter original URI host or authority, use a proxy, perform
   a second OS lookup, trust arbitrary input names, accept Host overrides or
   resolve aliases/canonical names. Maintain normal TLS SNI, full chain trust,
   and endpoint hostname verification against the original DNS name. Verify
   actual connected peer before attaching credentials/sending HTTP data;
   never rely on a post-HTTP check. Disallow redirects, including same-origin,
   HTTP upgrade/downgrade, auto-auth challenge, cookies and transparent retry
   unless separately policy-reviewed. One-attempt client/connection lifetime
   first; no implicit pool or HTTP2 cross-origin coalescing. Prove any later
   explicitly bounded pool rechecks authority, validated peer and freshness.
2. Enforce separately configured bounded DNS, connect, TLS/read/write and
   total monotonic deadline (includes retry backoff); cancellation closes
   resources. Stream bounded response bytes before buffering/decoding, including
   decompression limits, headers and error bodies; no trusting Content-Length.
   Bound request size and simultaneous attempts, no fallback/redirect, redact
   failures. No generic public-network or credential egress unconditionally.
3. Test with actual supported client in a synthetic isolated network, no
   external DNS/request: deterministic mixed and changed answers; allowed
   peer chosen only from first exact set, second attempt new private answer
   denied; wrong port, alternate name, redirects and proxy attempt denied
   before connection. TLS server with fixture CA and matching/nonmatching SNI
   and hostname certificates, no overridden verifier; correct DNS host with
   frozen numeric chosen peer only, wrong cert/host fails. Verify actual socket
   target, no second resolver/fallback, no data to forbidden peer, deadline and
   cancellation/size limits, invalid/truncated/chunked/compressed response caps.
   Separate test-only address policy may permit explicitly isolated loopback
   server for transport tests; production policy must never do so. Deployment
   layer firewall/metadata deny, tenant-scoped destination/credential binding,
   production configuration and DNS policy changes require their own evidence.
   Only after these gates should the new client replace #36 or the separate
   OAuth credential refresh/HTTP/connector/MCP clients. No partial bypass
   or live route in this change.

## Test and references

Branch-only hosted verification runs all common module ordinary tests and
strict named XML gates for all seven PublicPeerPlan cases and eleven existing
OutboundUrlGuard cases. The existing live preflight/redirect containment remains
unchanged. No added dependency, endpoints, auth/session, permissions, secret
capture or raw diagnostic logging; OWASP API7 protection is only a dormant
selection contract and remaining API4/10 resource/transport gates explicit.

Primary references (reviewed Dec 31, 2026):
- [JDK 21 HTTP Client Builder API](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpClient.Builder.html)
- [Apache HttpClient DnsResolver SPI](https://hc.apache.org/httpcomponents-client-5.7.x/current/httpclient5/apidocs/org/apache/hc/client5/http/DnsResolver.html)
  (API design reference, not installed/specified production version).
- [IANA IPv4 special-purpose address registry](https://www.iana.org/assignments/iana-ipv4-special-registry/iana-ipv4-special-registry.xhtml)
- [IANA IPv6 special-purpose address registry](https://www.iana.org/assignments/iana-ipv6-special-registry/iana-ipv6-special-registry.xhtml)
- [Existing trigger HTTP egress containment](./TRIGGER_HTTP_EGRESS.md).
