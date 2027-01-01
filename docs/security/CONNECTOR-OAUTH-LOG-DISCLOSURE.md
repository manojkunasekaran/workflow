# Connector OAuth callback disclosure boundary

Authorization state, connector identifiers, credential IDs, provider response maps and
exception details are not log metadata. The controller now emits only fixed operation
outcomes, including initiation, mismatch, invalid provider response, exchange failure,
verification failure and saved credential. A callback exchange error redirects with
fixed guidance rather than copying a provider exception into the browser's URL.
Before any state mutation or provider exchange the exempt callback now revalidates current sign-in mode via UserAuthService.requireUser, exact initiating user and session active organization, current tenant access (including the existing platform-admin semantics), and organization existence. A count-only bound unexpired state delete must consume exactly one record before exchange; missing, denied or expired callbacks no longer delete pending states, with TTL cleanup retained. Managed/custom definition selection, credential saving and success redirect contract remain unchanged.

The account and tenant reads are not an atomic cross-collection revocation fence: concurrent revocation between authorization and exchange remains a separate guarded-source readiness issue. The count-only repository delete prevents two callbacks from both claiming the same state, but the actual Mongo concurrent race has not yet been independently tested. Integration depends on the central current account-mode check.

Regression: real UserAuthService against mocked current account repository, stale demo in OAuth mode, explicit demo mode, membership removal, switched tenant, state already consumed and ordinary authorized OAuth callback; other mocked connector OAuth controller calls exercise initiation (state is
still sent to the provider but not logs), invalid response / thrown failure (no
secrets in logs or errors), and verification failure after successful credential
storage (preserve success, no credential identifiers in logs). No external provider
request, actual network credential or production logging access. Lower-level
client/driver logs, gateway logs and previously retained records remain separate
privacy gates; CodeQL must be re-run on the exact integrated head.
