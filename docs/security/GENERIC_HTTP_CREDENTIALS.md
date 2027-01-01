# Stored secrets and generic HTTP requests

A workflow controls the destination of a generic HTTP task, poll request, and subscription registration or removal request. A stored credential ID grants neither authority to send that credential to the workflow's URL nor consent to continue without authentication. The server rejects such configurations before fetching or decrypting a secret, constructing a network client, or sending the request. A public-network address check is not a credential destination binding.

This also applies to trigger presets rendered into editable generic requests: a preset's label does not authenticate its final destination. Existing saved references remain in the workflow definition and fail explicitly. Use a dedicated connector that binds the credential to its approved destination. Clear an old reference only when unauthenticated operation is actually intended. Do not paste a vault secret into a workflow definition or URL to bypass this restriction.

Requests without saved credential references keep their existing handling. This change is not a general egress firewall or a claim that every transport pins DNS, bounds payloads or filters all request-owned headers. The standard AI execution path remains separate and uses only explicitly selected tenant-owned BYOK credentials, subject to its provider-specific binding.

To support reusable generic HTTP credentials in the future, add write-authorized destination bindings to the credential definition, migration and revocation controls, and enforce them on each actual network send including redirects and retries. Never infer that authority from a workflow-authored URL.
