# Credential list identity and asynchronous safety

The credential list is keyed by actor, active organization and selected connector. Switching any of these discards the old rows, selected credential and editor draft, including when the parent remains mounted. A current-session predicate and monotonically increasing request generation prevent an obsolete request, retained refresh/open callback or old mutation completion from refreshing or overwriting the current list. Errors no longer log raw transport details; loading and action buttons have accessible names, and deletion failure warns that its outcome is unconfirmed.

This is a client isolation and lifecycle boundary, not authorization. Server authorization is still required for every credential operation. A request already dispatched cannot be undone by a client context change; no new automatic mutation retries are introduced. The current predicate uses the auth-store identity, so the sequence of server session switching and store updates remains a wider application concern. This does not change provider OAuth behavior or other credential entry points.

Regression tests exercise the actual list and its imperative handle with controlled transport responses and an isolated editor. CI should require strict lint for CredentialsList.tsx and CredentialsList.test.tsx, full build, unit tests and browser smoke.
