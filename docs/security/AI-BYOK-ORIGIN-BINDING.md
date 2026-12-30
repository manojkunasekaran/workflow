# AI agent BYOK credential origin binding

## Threat and invariant

Previously an AGENTS_TASK could select an existing integration credential and override
its outbound URL with an arbitrary workflow expression. The provider adapter attached
the resolved key to that destination. Missing credentials could also fall through to
an unauthenticated call and PLATFORM credentials were accepted. Gemini embedded its
key in the query string. The workflow editor is not a credential trust boundary.

AGENTS_TASK now requires an explicit accessible PERSONAL or ORG_SHARED credential
whose connector identifies OpenAI, Groq, Mistral, Anthropic, Gemini or Azure OpenAI.
The existing CredentialProvider still performs ownership checks and decryption; the
AI binding also explicitly rejects absent, foreign, malformed or PLATFORM credentials.
A known provider uses an exact HTTPS host (default or explicit port 443), no userinfo
or fragment. Azure requires the saved credential-owned endpoint on a specific
resource.openai.azure.com host; an override must match that exact resource host.
A resolved override and final adapter-built URI are both checked before transport.
The Java HTTP client never follows redirects. Gemini uses x-goog-api-key; Azure
uses api-key only. Validation or transport failures emit generic errors without
credential material or full raw exception. This does not change other executors.

## Compatibility / rollout

Select the provider-specific connection, not an unbound generic API key/bearer token.
Existing custom proxy, local/anonymous and platform-funded AI calls are intentionally
blocked until a tenant-authorized destination policy and separate non-secret local
model mode exist. Existing standard provider overrides on the matching HTTPS origin
remain usable; Azure requires its full stored deployment endpoint, with API version.
Standard defaults use their actual API endpoints. The task editor exposes all six supported provider connections using the API
connector ID, omits generic and platform-funded choices, requires a connection,
flags saved incompatible or unavailable IDs without changing them, and explains
safe endpoint overrides. The creation panel only offers supported provider
connectors and selects a new ID only after the credential list confirms eligibility. No client-side check is security authority.
Scheduled/background executions do not have a verified human actor in the current
execution context and therefore require ORG_SHARED connections; do not silently infer
the workflow owner as that actor.
Audit existing definitions and migrate connections before enabling in production.

## Acceptance / residual risk

Focused unit tests build real provider HttpRequests with synthetic credentials,
test URL confusion, HTTPS/port restriction, Azure resource matching, Gemini header,
and ownership/platform/missing cases. Executor tests reject before adapter/tool
prefetch. Mocked HTTP transport tests exercise the actual executor, including a
valid adapter request, altered adapter URI rejection before send, and non-success
status rejection before parsing (stream body closed on redirect). No actual
provider calls or real credentials are used. Credential-resolution failures return
a generic failure before provider work; the existing shared EncryptionService
exception logging remains separate hardening scope. Non-success HTTP status is rejected before response parsing. Separate work
remains for generic HTTP/MCP DNS/pinning and
network egress policy, key rotation, safe provider response storage, token quotas,
API credential validation/verification endpoints, and live failover/load testing.
TLS server verification and strict origin are necessary but not a complete SSRF or
data-leakage solution. This candidate does not enable new deployment configuration,
modify public API schemas or change credentials for any other connector.

The provider directory is keyboard-operable. A stale saved selection must be
replaced before running the task, but the draft value is not removed automatically.
Run the standalone synthetic UI gate with
`yarn playwright test --config playwright.byok.config.ts` (install the pinned
Chromium browser first). It runs a separate loopback-only Vite server, denies
unmatched REST and external browser requests, and checks provider options,
keyboard selection and directory navigation, and required/migration feedback.
It does not contact the backend or any provider.
