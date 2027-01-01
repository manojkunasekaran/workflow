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

## AI execution request limits

The core service enforces AI-specific ceilings before any credential lookup or
tool discovery. Deployment operators can configure them using Spring properties:

| Property | Default | Meaning |
|---|---:|---|
| workflow.ai.max-loops | 20 | Maximum model requests in a ReAct invocation |
| workflow.ai.max-output-tokens | 8192 | Maximum requested output tokens per model request |
| workflow.ai.max-tools-per-call | 64 | Maximum offered tools and returned tool-call entries per model response |
| workflow.ai.max-mcp-calls | 50 | Maximum outbound MCP calls configured for an agent run |
| workflow.ai.max-mcp-timeout-seconds | 120 | Maximum configured outbound MCP call timeout |

Existing defaults (10 ReAct loops, 20 MCP calls and 30-second MCP timeout)
remain. SINGLE_CALL executes one provider request; an omitted maxTokens is now
explicitly bounded to 1024 output tokens for every supported provider rather
than allowing unbounded provider defaults. An explicit allowed maxTokens is
passed unchanged. Invalid/over-limit parameters fail before credential and
network work; zero MCP calls remains a valid way to disallow MCP invocation.

Streaming tool indices are checked before list allocation, with invalid/oversized
indices failing the invocation. Successful response streams are always closed;
per-turn usage snapshots are consolidated once per provider turn, then summed
with checked arithmetic across turns. Non-streamed usage receives the same
overflow/non-negative checks. No new provider or platform-owned credentials
are enabled. This is not a distributed token reservation ledger, and providers
that do not report usage still cannot be reliably billed from these counters.
Provider request timeout and MCP invocation timeout do not establish a strict
whole-agent wall-clock deadline; further work is needed to enforce body-stream
duration, total input budget, and provider-specific streaming usage semantics.

## Provider response byte budgets

The executor no longer uses unbounded JDK `ofLines` or `ofString` body handlers. It owns the streamed input body, closes it on success, parse failure, non-success status or budget exhaustion, caps bytes before accumulation/decoding (with bounded 8 KiB buffered read-ahead), and decodes only strict UTF-8. SSE uses byte-level line framing (LF, CR or CRLF) and a separate line ceiling, including an unterminated line. Raw response bytes include metadata/usage and line delimiters. Per-turn and cumulative run budgets apply even when a provider lies about token counts. Provider-generated text, tool IDs/types/names and arguments are charged by UTF-8 bytes across chunks and turns before appending or publishing; malformed text is denied. Streaming arguments use builders and are materialized once after a successful bounded stream, not repeatedly concatenated. No tool invocation follows an overflow in the current response. Earlier completed tool effects or previously streamed text cannot be undone; the executor fails generically, does not automatically repeat them, and preserves interrupt status. Tool failure diagnostics no longer forward raw exception or downstream task error messages.

| Property | Default | Hard upper safety ceiling |
|---|---:|---:|
| workflow.ai.max-response-bytes-per-turn | 1048576 | 8388608 |
| workflow.ai.max-response-bytes-per-run | 4194304 | 33554432 |
| workflow.ai.max-sse-line-bytes | 65536 | 262144 |
| workflow.ai.max-decoded-provider-bytes-per-turn | 262144 | 2097152 |
| workflow.ai.max-decoded-provider-bytes-per-run | 1048576 | 8388608 |

Invalid configured values fail closed before credential lookup. All ceilings are positive; a run ceiling may intentionally be tighter than a turn ceiling. Tests cover oversized unterminated line and nonstream body before parsing, multi-byte decoded text and fragmented arguments, cross-turn cumulative raw/decoded budgets with actual ReAct continuation, closure on rejection and existing valid responses. No real credentials or provider calls.

The JDK request timeout is provider-adapter configured and does not reliably bound a body after headers when using an input-stream body handler. This change deliberately makes **no hard body idle/wall deadline claim**; a tested cancellable transport/subscriber that aborts a stalled body and prevents late callbacks remains a required release gate. Provider return-body retention is still bounded by raw-byte limit but must be classified/encrypted or disabled under the separate audit/privacy policy. Input/model prompts, tool discovery and tool-return payload sizes, overall agent deadline, distributed token admission and actual provider quotas remain separate gates.
