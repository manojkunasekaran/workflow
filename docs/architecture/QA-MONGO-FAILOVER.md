# QA three-node replica-set election gate

This standalone synthetic fixture is separate from the existing single-node transaction fixture.
All three real mongod instances use the same previously verified pinned Mongo image.
The Compose project uses one internal-only network and three run-specific named volumes;
no host ports, external networks, credentials, production data or application configuration.
CI uses a uniquely named project, hard timeouts, and always tears down only that project's resources.

The shell fixture initializes a fresh three-member voting replica set, waits for one primary
and two healthy secondaries, commits three related synthetic documents in one majority-journaled
transaction, then deliberately steps down the current primary for sixty seconds with a bounded
secondary catch-up period. It observes a different writable primary and confirms that the old
primary is now a secondary. Majority reads confirm exact pre-election committed state.
A second majority-journaled transaction succeeds on the elected primary and exact counts
rule out duplicate/missing synthetic documents. The test deletes its synthetic database and
CI deletes the isolated volumes even on failure.

Run only against this isolated fixture:
`docker compose -p wap-qa-failover-local -f docker-compose-qa-mongo-failover.yml run --rm qa-failover-test`
and clean that project's volumes with
`docker compose -p wap-qa-failover-local -f docker-compose-qa-mongo-failover.yml down --volumes --remove-orphans`.

This is real database election and majority-transaction durability evidence, not application
driver failover, unknown commit labels, abrupt process crash/network partition or SLA proof.
No claim of recovery of in-flight transactions; deterministic interrupted commit and Java
admission/outbox correctness during election remain separate gates. Do not merge the fixture
into production Compose or deploy it to the user's database.
