# Implementation milestones

| Phase | Delivered scope | Evidence |
|---|---|---|
| 0 | Legacy server retained in kv | [Original audit](docs/AUDIT.md) |
| 1 | Logical ticks, PreVote, elections and replication | raft-core tests |
| 2 | Seeded scheduling and fault injection | :sim:quickChaos |
| 3 | WAL, hard state, simulated crashes and batching experiment | raft-storage tests and :bench:storageBenchmark |
| 4 | Retried writes, sessions, ReadIndex and history checking | sim tests and tools/porcupine-check |
| 5 | Snapshot transfer, compaction and recovery | :bench:recoveryBenchmark and storage tests |
| 6 | Learners and single-server configuration changes | raft-core tests and :sim:chaos |
| 7 | Controller and shard migration in simulation | :sim:shardChaos |
| 8 | Single-group TCP runtime, proxies, metrics and deployment files | :server:realChaos and [benchmark notes](docs/RESULTS.md) |

## Open work

Real-network shard routing and migration, a TCP membership administration API, randomized election deadlines, integration of group commit into the server, and operational hardening remain open. The Compose files describe a local demonstration. See the [architecture](ARCHITECTURE.md) for safety assumptions.
