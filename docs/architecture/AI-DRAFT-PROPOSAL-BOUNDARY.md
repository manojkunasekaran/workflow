# AI-assisted authoring: review-only structured skeleton proposal v1

## Threat and boundary

Model output is untrusted input, not a workflow specification, authorization context or a command. Prompt injection can ask the model to return a hidden tool call, a secret, arbitrary execution code, a new tenant identity or a request to publish. Passing such output directly into the existing mutable `WorkflowDefinition` / polymorphic `TaskParameters` deserializer would permit unintended field/type selection, graph manipulation and side effects.

This common-layer parser, now used by the supplied-proposal validation path, accepts only one strict bounded UTF-8 JSON object, checked with existing Jackson. No polymorphic/default typing, model-originated map-to-entity conversion, raw error/prompt logging, tool invocation, expression evaluation, network, secret resolution, repository or direct route authority, apply, save, publish or execute. The output is an immutable, redacted, review-only candidate with generated local step placeholders, **not** an actual saved draft or an execution permission. No fake model call, provider token or platform-funded model. Real AI chat authoring is not enabled.

## Exact v1 grammar

Envelope includes exactly `schemaVersion:1`, `trigger:"MANUAL"`, and nonempty `tasks`. A task includes exactly `taskId`, `type`, `nextTaskId`, and `parameters`. The local IDs are generated positions `step_1`, `step_2` etc, in list order. Every nonfinal nextTaskId must be the immediately following local ID, final must be JSON null. No caller-chosen IDs, dangling references, hidden/unreachable tasks, cycles, branches, tool markers or arbitrary edge fields. Native task allowlist:

- WAIT: exactly a numeric integral `duration` in milliseconds. Minimum uses repository `WaitTaskParameters.MIN_DURATION_MS`, with per-task and total wait ceilings, still requires human review. No expressions.
- DATA_TRANSFORM: exactly an operation enum JSON_STRINGIFY or ARRAY_FLATTEN. No source data, expression or binding is accepted. Input **must** be configured at human review by a future authorized apply flow. This is an incomplete skeleton, not ready to run. No regex, XML, JSONPath, script, external connector or API task.

Example:
```json
{"schemaVersion":1,"trigger":"MANUAL","tasks":[
  {"taskId":"step_1","type":"WAIT","nextTaskId":"step_2","parameters":{"duration":1000}},
  {"taskId":"step_2","type":"DATA_TRANSFORM","nextTaskId":null,"parameters":{"operation":"JSON_STRINGIFY"}}
]}
```

Reject every unknown field at every level (even apparently harmless extension metadata), duplicate keys, trailing content, invalid/alternate encodings, wrong type/coercions, malformed nesting, and every arbitrary text value including model labels, prompt, descriptions, IDs, inputs, defaults, URL, credential values or references, provider/endpoint keys and embedded code. Approval of a structured skeleton does not certify a model did not see or leak a secret; do not send sensitive raw workflow payloads to a model. There is no general-purpose secret detector; numeric waits are accepted only as bounded durations. Free-form model text and raw model response must not be retained or logged.

Typed Limits defaults: 8 KiB UTF-8, 16 tasks, 15 edges, 60-second individual and 180-second aggregate WAIT. Hard ceilings 16 KiB, 32 tasks, 31 edges, 300-second individual and 900-second aggregate WAIT. Structural depth 6, string length 64, JSON numeric lexical length 12. Future platform configuration may tighten Limits, never exceed hard ceilings. All errors return an empty result without raw diagnostic, and no accepted input has a route to persistence or execution in this class.

The existing API `WorkflowDefinitionValidator` enforces actual workflow name, task IDs, task-specific and graph/branch checks, credentials and trigger policy. It depends on repositories and organization context and is intentionally NOT invoked in this pure common-layer parser. The ordered simple spine is a stricter supported subset of the actual nextTaskId graph convention; both explicit native task types and allowed operation enum are from existing model. The human-edited authoritative draft must subsequently be reconstructed and validated in the real API layer, not deserialized directly from model output or from a serialized Candidate, and must pass all existing graph/input/credential/tenant policies. No direct conversion method is provided.

## Future BYOK integration, not implemented

The existing product contains scoped AI runtime origin binding (owned PERSONAL/ORG_SHARED provider-specific credential, exact approved HTTPS host, no redirects, no platform-funded credentials), not authoring-provider authorization. An authoring integration needs its own fresh caller/org/workflow edit authorization, user-selected owned BYOK connection via authorized credential store, explicit provider/key/origin restrictions, strict transport/time/token/response-byte quotas and no tool execution. The model must never see plaintext provider keys, tenant credentials, privileged context, raw audit or unrequested private data. Prompt input/response and model output are untrusted across that boundary; no automatic retries of material external operations, no trusted model-declared permissions. No blank or platform fallback.

Separate proposal preview from explicit apply. Human must review visible native steps, waits, required input bindings and intended changes; server independently authorizes current tenant/workspace/actor and expected editable draft revision; no writes before the explicit reviewed apply, no publication/activation as part of apply, stale revision fails closed. Bind actual authorized request ID, model/provider metadata and accepted review outcome in canonical typed audit, never raw prompts/keys/outputs. Any future live endpoint needs schema/size/rate/idempotency/revision/tenant policy enforcement and separately audited encrypted purpose-bound retention if necessary, not blanket payload persistence. Execution/publish permissions remain separate. Full graph validation, provider responses/requests, error redaction, secret rotation, retrieval access, model spend and UI/accessibility tests remain gated.

The real supplied-proposal validation route is documented in AI-PROPOSAL-REVIEW-UX.md. It uses server-derived session/tenant context and exact saved draft revision with bounded metadata scope checks, canonical request-admission audit and a strict raw-body cap, not the workflow entity deserializer. No mass assignment, privileged invocation, external destinations, provider spend or writes. Actual provider authorization, distributed quotas, SSRF/egress and apply lifecycle remain separate gates.

QA: six focused pure tests exercise accepted immutable candidate and exact native types, malformed/duplicate/trailing/coercion and UTF-8 rejection, every unsupported current native task/trigger/transform enum, forbidden secret/token/free-form fields at all levels, unknown/dangling/cyclic/disconnected/local ID errors, byte/depth/string/task/edge/per-wait/total limits. Tests use synthetic strings only and contact no model, provider, database, or other service. Actual CI branch-only unit gate verifies XML counts and all ordinary common tests.
