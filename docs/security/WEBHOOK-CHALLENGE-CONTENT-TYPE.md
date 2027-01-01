# Webhook challenge reflection content type

The configured challenge GET is a protocol echo, not HTML. Its original raw
challenge value is returned with explicit UTF-8 text/plain and nosniff/no-store,
even when a browser requests HTML. JSON challenge responses retain the configured
response field and exact challenge value, but JSON escapes all controls with
Jackson and emits explicit application/json plus the same browser/cache headers.
The callback resolver, token check, GET/POST behavior and signature checks remain
unchanged; no real webhook traffic or provider configuration is touched.

Real MVC integration uses the actual controller and verifier with synthetic
configured challenge values, hostile HTML/JSON characters and explicit HTML Accept,
proves safe media type, exact protocol content and no execution side effects.
Fresh CI and CodeQL on the exact integrated head are required to substantiate the
XSS finding disposition.
