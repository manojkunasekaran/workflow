# Connector and integration write authorization

## Threat and controls

An ordinary member could previously change organization-owned connector definitions and integrations. Worse, an integration could reference another organization's connector ID or set its scope to SYSTEM and publish it to every organization. The existing authorization layer now enforces the following policy:

| Operation | Member | Organization administrator | Platform administrator |
|---|---|---|---|
| Discover enabled authorized connectors and published public SYSTEM integrations | Allowed | Allowed | Allowed |
| Create/update/delete connectors in active organization | Denied | Allowed | Allowed |
| Create/update/delete SYSTEM connectors | Denied | Denied | Allowed through platform routes |
| Mutate USER integration (including publish/deprecate and workflow assignment/removal) in active organization | Denied | Allowed | Allowed |
| Mutate SYSTEM integration in active organization | Denied | Denied | Allowed |

Foreign resources return 404 for otherwise-authorized writers. A caller lacking the required role returns 403 independent of object existence. Creation cannot select a database row by client-provided ID. Connector lookup delegates to the existing scoped registry, including SYSTEM fallback for USER integrations, and never uses a globally unscoped connector lookup. SYSTEM integration references must resolve using system-only lookup at creation and publication; legacy published SYSTEM integrations with unavailable/private references remain visible to their owning organization but are not returned to other organizations. Published valid SYSTEM integrations remain discoverable and readable. Existing active-organization workflow assignment checks and audit operations are unchanged.

## OWASP API Security Top 10 review

1. Object-level: scoped read/write and workflow assignment queries; cross-organization 404.
2. Authentication: reuse existing authenticated context and guards.
3. Property-level: integration uses existing explicit DTOs; connector ownership/row ID remains server-controlled.
4. Consumption: existing request limits retained; business quota work is separate.
5. Function-level: organization-admin and platform-admin guards on privileged mutations.
6. Sensitive flows: connector/integration mutation requires elevated role; connector action testing remains available under its existing scoped credential policy.
7. SSRF: this change adds no outbound request paths; common egress hardening is separate.
8. Misconfiguration: no role bypass or deployment configuration introduced.
9. Inventory: no new endpoint or legacy mutation path introduced.
10. Third-party API consumption: no new external response handling.

Regression coverage: ConnectorControllerTest tests HTTP 403 for all member write routes and normal reads; AdminConnectorControllerTest ensures ignored row ID/scope; IntegrationServiceTest exercises real organization/platform access guards with member, organization admin, and platform admin, scoped connector resolution, published SYSTEM discovery and legacy private-reference suppression. Full Maven/CI verification remains a release requirement.
