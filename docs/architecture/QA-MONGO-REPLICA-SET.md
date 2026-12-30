# Local QA MongoDB transaction fixture

The existing QA Compose files use standalone MongoDB. Do **not** change a
deployed database or enable quota admission to run this fixture. This
standalone Compose project intentionally adds no public ports, does not share
the existing QA network or volume and accepts no real credentials or data.

The exact MongoDB 8.0 patch tag and registry manifest-list digest are pinned for
reproducibility (Linux amd64 / arm64). The digest was calculated from the official
Docker Hub registry response for `mongo:8.0.40-noble` and matched its
`Docker-Content-Digest` header. Keep both updated together and scan the image
before reuse. See the
[official image tags](https://github.com/docker-library/official-images/blob/master/library/mongo).
It is a single-node, no-auth, non-TLS replica set intended only for synthetic
local tests. It cannot demonstrate availability, failover, unknown commit
recovery, contention or production security.

## Run

From the repository root with Docker Engine and Compose v2:

```sh
docker compose -f docker-compose-qa-replica-set.yml config --quiet
docker compose -f docker-compose-qa-replica-set.yml run --rm qa-mongo-transaction-smoke
docker compose -f docker-compose-qa-replica-set.yml down
```

The smoke command starts the database and its bounded initializer, waits for
PRIMARY and a successful initializer exit, then runs a real snapshot-read,
majority+journal transaction plus abort assertion using a separate observer
session. Socket and outer process timeouts bound failure handling. It exits non-zero on failed
assertions, topology/readiness or transaction errors. The disposable test
database name is unique per run and only that database is removed by the test.
The dedicated volume persists across restarts; initialization validates the
existing configuration without force-reconfiguring it.

For a separate parallel test, use a unique `-p wap-qa-rs-<job>` project name
on **every** command. Remove the dedicated test volume only when you
explicitly intend to discard its synthetic data, using
`docker compose -f docker-compose-qa-replica-set.yml down --volumes` (with the
same project name). Never combine this file with deployment Compose files.

Future backend integration runners must join the isolated test network and
use an explicit replica-set URI, e.g.
`mongodb://qa-mongo-rs:27017/wap_qa?replicaSet=wap-qa-rs&w=majority&journal=true&readConcernLevel=majority`.
No host port, standalone fallback, app-wide transaction manager, or changes to
existing production/local configuration are introduced. Application tests
must still verify their own session/transaction manager, indexes, concurrent
admissions, rollback, and multi-node failover/unknown commit handling.

## Branch-only CI

The dedicated QA workflow runs on pushes changing fixture files on
`dot/qa-mongo-replica-set` only. It executes the real smoke test, stops the
containers while retaining the synthetic volume, then runs again to verify
repeat initialization and transaction behavior against the retained replica-set
configuration. A unique per-run project name isolates the network and volume;
bounded logs on failure and always-run cleanup remove only that project and its
fixture volume. This is separate from production CI/image deployment workflows.
A passing run proves this fixture only, not Java admission or failover correctness.

## Security scope

No application endpoints, auth/session/tenancy/policy/secret handling, or
production config changes. Isolation comes from the private internal Compose
network, distinct persistent volume, no published ports, synthetic data,
unprivileged shell runners and read-only fixture mounts. Host Docker
administrators and containers explicitly joined to the fixture network are
trusted; the no-auth fixture is unsafe on a shared/untrusted network.
No production migration or deploy is authorized by this QA fixture.
