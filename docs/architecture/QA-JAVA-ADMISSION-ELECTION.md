# Real Java admission election QA

This stacked QA-only candidate reuses the exact verified three-node Compose and shell fixture.
CI first populates Maven dependencies and executes normal unit tests on its host. Its test
client reuses host Java 21 and Maven read-only mounts plus a dedicated CI workspace/repository
inside the pinned official Mongo image, offline, on the internal fixture network. No host ports,
arbitrary URI, user credentials or repository production settings. The Java test guards the
replica name and exact three synthetic host identities before creating a uniquely named database.
It commits one linked admission and performs another deliberate primary stepdown. The same Java
client must discover a different primary while the old one is secondary. It verifies majority
reads of committed links, identical scoped key replay with unchanged counters and root ID,
new accepted root with exact counter increments and excess quota denied. Synthetic schema and
authorization only. Cleanup drops its synthetic database and CI removes isolated volumes.

This does not inject an interrupted commit or prove uncertain commit labels, production topology
security, active routes, real worker recovery, partitions or throughput. QA-only, never deploy.
