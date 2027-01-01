# CodeQL evidence and release gate

The required existing CodeQL matrix still uploads security-extended scanner results. Its exit status means the scanner completed, not that the product has no findings. Each matrix job now summarizes **actual** generated SARIF at the observed action output location (`../results/java.sarif` or `../results/javascript.sarif`). The summary records raw result counts by rule security-severity band (crit ≥9, high ≥7, medium ≥4, low >0, none =0, unknown absent/ambiguous/invalid), suppression metadata count, and up to 100 aggregated rule/level/repository-relative-primary-file and bounded numeric line rows. Totals include omitted rows and suppressed records. Missing/malformed/oversized SARIF fails the evidence step rather than asserting zero; unit tests cover the projection and evidence bounds. Scanner messages, source snippets, suppression reasons, absolute/outside-repository and invalid paths are not rendered. Existing scanner upload and settings remain unchanged.

Raw per-language SARIF results are not unique current open GitHub alerts; baseline and suppression state can affect the alert list. No numeric assertion of cleared findings is made without inspecting scanner results and the corresponding alert disposition. The first product summary establishes the actual baseline; it does not suppress any finding or weaken an existing check. Review every critical/high finding and unknown security severity with an explicit disposition and corrective evidence. Review medium/low findings, prioritizing exploitable tenant/data/credential and execution boundaries. Resolve blockers and verify the actual release-head results, including dependency/image advisory review and independent threat-model review. Once the inherited backlog is reviewed, make the agreed severity threshold an enforced gate on actual SARIF/alert state; a high/critical finding or unresolved unknown security severity is a release blocker, not an exception inferred from a green scan. No auto-dismissal, arbitrary allowlist, or blanket suppression. This evidence step is not a full vulnerability or production certification.

## Day 1 measured findings and dispositions pending review

- Baseline [6a7a0c96 scan](https://github.com/manojkunasekaran/workflow/actions/runs/52914278129): Java 11 high and 13 medium; JS/TS zero. No critical, unknown or suppression metadata.
- [1959d86a](https://github.com/manojkunasekaran/workflow/actions/runs/52915032361): Java 4 high, 13 medium after secret-free variable logging, bounded crypto and CSV handling. [40539c0c](https://github.com/manojkunasekaran/workflow/actions/runs/52915596357) had 3 high, 11 medium after connector OAuth logging and current tenant binding. Its frontend lint failure was corrected in e503a0f0; use exact CI results, not an aggregate as a release claim.
- Latest verified product [e1668c41](https://github.com/manojkunasekaran/workflow/actions/runs/52916474398): Java 3 high, 0 medium; JS/TS 1 high (remote property injection in the scope-keyed insights refresh object). All 13 initial medium records are absent with code changes, not suppression. The insights correction replaces dynamic object properties with a typed Map and tests adversarial identifiers; verify fresh scan, not assumed clearance.

**Three remaining Java records, not dismissed:**

1. DataTransformUtils:382, potentially weak cryptographic algorithm. The explicit user-selected legacy MD5 workflow checksum is collision-prone; SHA-256 is default, and the UI now warns against any security-sensitive use. Do not silently change existing workflow outputs. Inventory all use sites and persisted versions, establish a version-aware policy/approved migration, then review the finding disposition; no production security authority may rely on MD5.
2. AuthController:93, user-controlled bypass. Primary location is provider claim consumption, not demo role selection. Account sign-in uses browser-bound state and PKCE, fixed provider HTTPS endpoints, no redirects on a dedicated actual transport, typed immutable verified identity and configured admin email check. Stale/unknown demo provenance fails closed in OAuth mode. The provider claims and privilege mapping still warrant independent end-to-end review, including identity binding, configured bootstrap, proxy/transport and organization authority. No dismissal based only on a green scanner.
3. WebhookEventController:47, XSS. The actual verifier and controller restrict the response to text/plain UTF-8 or correctly escaped application/json, with no-store/nosniff. Real MVC tests use HTML Accept and malicious-markup-shaped challenge text, preserve exact protocol data, and reject unexpected content type. Validate the deployed proxy/media type and browser behavior before adjudicating this scanner record. Arbitrary HTML reflection is not authorized.

Do not merge or deploy with unresolved release-blocking findings, and keep the full CI/scanner evidence at the final candidate head. Additional dependency and image advisory reviews are separate.

## Enforced image publication policy

The existing main push image workflow previously depended only on reusable CI.
The independent CodeQL workflow's successful analysis/upload meant scanner
execution completed, not that security findings were cleared; main images
could be published with high-severity findings in parallel.

Build now calls the existing CodeQL workflow on the same triggering commit
with `release_gate: true`. Both normal CI and every language matrix job must
succeed before any image build/push job can start. The independent main-push
CodeQL trigger is removed to avoid paying for a duplicate scan; PR and weekly
CodeQL triggers remain evidence/report-only, with invalid or missing SARIF still
failing their scanner evidence step. The caller grants only contents read and
security-events write to the scanner job, and package write only to the image
publisher. No new workflow or repository token is introduced.

The exact SARIF records, before any summary-row truncation, determine the
release gate. Severity >=9 is critical, >=7 high; absent, invalid or ambiguous
severity or invalid rule identity is unknown. Any critical/high/unknown
record blocks release, even if scanner suppression metadata is present.
There is no baseline, global exclusion, allowlist or bypass switch in the
image publisher. Missing, malformed or oversized evidence fails closed
rather than reporting zero. No raw SARIF messages, snippets or suppression
justifications are copied into logs. A false-positive exception policy, if
the owner ever approves one, must be auditable, finding-specific, expiring,
and independently validated; no exception mechanism is included now.

Ordinary PRs remain reviewable while inherited findings are remediated.
The strict release path adds no extra main-push scan compared to the previous
independent main CodeQL workflow, but now waits for both languages before build.
Failures prevent image publication, including the three latest/SHA tags.
This does not prevent a repository administrator from directly publishing or
editing workflows, and does not replace main branch protection, reviewed
workflow changes/environment controls, dependency CVE/SBOM/image scanning,
authorization/operational fault tests or final owner release approval. A
successful static-analysis threshold gate is not production certification.

Tests cover critical/high/unknown and suppressions, malformed rule identity,
ordinary report-only behavior, medium and zero-record release success and
missing/malformed fail-closed evidence. Reusable workflow invocation and
permissions are reviewed in source but must be validated in an authorized
release-context dry run; ordinary PR CI exercises the scanner/evidence script,
not the main image publish path. Do not merge, dispatch or publish solely
to test this change without the release owner's explicit approval.
