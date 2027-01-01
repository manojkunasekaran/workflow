## Summary

<!-- Describe what this PR changes and why. Link any related issue (e.g., Closes #123). -->

## Checklist

- [ ] Respects layer boundaries (`foundation` -> `capability` -> `engine` / `ingress`)
- [ ] Unit/integration tests added or updated (happy path, negative path, edge cases)
- [ ] No hardcoded secrets, tokens, or credentials
- [ ] Backend verified (`cd backend && mvn -B -ntp verify`)
- [ ] Frontend verified (`cd frontend && yarn lint && yarn build && yarn test:unit:run`)
