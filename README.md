# J-Raft v2

J-Raft is a Java key-value store with a replicated log, crash recovery and fault-injection tests. The **TCP server runs one Raft group**. The **deterministic simulator** also runs a shard controller and multiple groups that migrate data and client sessions under load.

[Architecture](ARCHITECTURE.md) · [Milestones](PHASES.md) · [Decisions](docs/DECISIONS.md) · [Bug diary](docs/BUGS.md) · [Results](docs/RESULTS.md) · [Legacy audit](docs/AUDIT.md)

## Build and test

Use JDK 21 (CI) or JDK 25 (tested on Windows). The Gradle 9.8.1 wrapper compiles against Java 21. The first build needs network access. Install Go 1.22 or later for [Porcupine](https://github.com/anishathalye/porcupine). Its integration tests can skip locally when Go or the dependency is unavailable. CI requires them.

From the repository root in PowerShell run

```powershell
.\gradlew.bat clean build --continue
.\gradlew.bat :sim:chaos -Pseed=1 -Pseeds=10000
.\gradlew.bat :sim:shardChaos -Pseed=1 -Pseeds=10000
.\gradlew.bat :server:realChaos -Pseed=1 -Pseconds=20 -Pruns=10
```

The build includes JUnit tests, 50 single-group seeds, 20 sharded seeds and a six-second TCP test. Start with the build. The longer runs above write thousands of histories. For a single simulation use `-Pseeds=1` with the failing seed. On Linux use `./gradlew` or the Makefile. Reproduce: `make chaos-one SEED=<n>` (sharded runs use `make shard-chaos-one SEED=<n>`).

Simulator histories live in `sim/build/histories/`. The standalone TCP task uses `build/histories/`. To check a TCP history independently on Windows run

```powershell
Push-Location tools/porcupine-check
go test -mod=mod ./...
go run -mod=mod . ../../build/histories/real-1.jsonl
Pop-Location
```

## What happens to a request

A client follows leader hints and retries with the same sequence number. The leader replicates PUT and APPEND through Raft. A majority of voters must store a current-term entry before the leader advances commitment by counting replicas. The server flushes dependent WAL changes before persisting commit progress and responds after application. Snapshots include the most recent write result per client. Use unique client IDs and one operation at a time per client.

GET uses ReadIndex to confirm leadership with a quorum and waits for application through a safe index. The [architecture](ARCHITECTURE.md) explains PreVote, election safety, recovery, learners and the simulated shard handoff.

## Fault testing

The simulator schedules ticks and messages from a seed. It injects partitions, duplication, loss, crashes, restarts and interruptions between storage calls. It checks histories for single-key linearizability and checks convergence after healing. The sharded workload also checks ownership after migration. The tests include negative controls for stale reads.

The local TCP harness connects three servers through proxies in one JVM. It uses real files and stops nodes without a final flush. Thread scheduling varies across runs. Only the separate Docker script sends SIGKILL to container processes.

## Benchmarks

```powershell
.\gradlew.bat :bench:clusterBenchmark :bench:failoverBenchmark :bench:storageBenchmark :bench:recoveryBenchmark --continue
```

The cluster benchmark compares 50% and 90% reads with 8 clients per group across 1, 2 and 4 independent groups on one host. Client count increases with group count. This measures static key routing and shared resource contention. See [historical measurements](docs/RESULTS.md) for earlier numbers and methodology. Hardware, filesystem and workload affect the results.

## Optional Docker demo

The Compose configuration targets a trusted development machine. The [Docker failover test](docs/RESULTS.md#docker-failover) passed on Windows with WSL 2. Use a fresh Compose project with empty volumes for the workload, which starts client sequences from scratch. Keep the unauthenticated control and client ports private.

```powershell
docker compose -p jraftdemo -f deploy/docker-compose.yml config
docker compose -p jraftdemo -f deploy/docker-compose.yml up -d --build
docker compose -p jraftdemo -f deploy/docker-compose.yml ps
.\gradlew.bat :server:workload -Pseconds=60
docker compose -p jraftdemo -f deploy/docker-compose.yml down
```

Wait for a leader before the workload. Check the three `/metrics` endpoints on ports 9101–9103 for `raft_is_leader`. Prometheus on 9090 scrapes each node every second. Grafana on 3000 provisions the J-Raft cluster dashboard. Client ports are 8001–8003. The proxy control API uses 9000. The shutdown command preserves node volumes. The Makefile's docker-down target removes volumes. The Bash chaos script targets the default Compose project unless COMPOSE_PROJECT_NAME is set.

## Module layout

```
raft-core/       RaftCore, Message, Output, LogEntry, Configuration  (pure logic: no I/O, threads, clock)
raft-storage/    FileStorage (WAL segments, CRC, fsync), HardStateFile, SnapshotFile, GroupCommitStorage
raft-transport/  MessageCodec, Frames, TcpTransport, ProxyTransport, RaftNode driver, StorageOutputHandler
kv/              ShardKvStateMachine, ShardKvServer (migration logic); the v1 server (default package)
shardctrler/     ShardConfig, Rebalancer (minimal moves), ControllerStateMachine
sim/             SimCluster/SimNode, ShardedWorld/GroupNode, SimNetwork, SimDisk (crash points), SimClock,
                 Nemesis, ShardedNemesis, ChaosTest, ShardedChaosTest, KvStateMachine, Clerk,
                 HistoryRecorder, LinearizabilityChecker
server/          KvServer (real node), KvClient, LocalCluster, RealNetworkChaos, ServerMain, ProxyMain,
                 WorkloadMain, MetricsEndpoint (Prometheus)
bench/           StorageBenchmark, RecoveryBenchmark, ClusterBenchmark, FailoverBenchmark
tools/porcupine-check/   Go checker (Porcupine KV model partitioned by key, HTML visualization)
deploy/          Dockerfile, docker-compose (nodes + proxy + Prometheus + Grafana), dashboard
scripts/chaos.sh chaos controller for the docker cluster
```

## Limitations

- The real-TCP runtime is **one** Raft group. Sharding and migration are verified in the
  deterministic simulator. A `ShardKvServer` process over `TcpTransport` is the next step.
- Election timeouts are **fixed and staggered per node** (single-group simulator: `9 + 2·id` ticks; real: 180/210/240 ms),
  not randomized. PreVote may require multiple timeout periods.
- `KvServer` flushes pending WAL changes before Raft sends and application; it does not yet use `GroupCommitStorage`.
- Real-network runs fix the *fault plan* by seed, not the thread interleaving. They are checked
  every time, but replaying one is not bit-exact like the simulator.

---

## The original v1 server

```bash
cd kv/src/main/java
javac *.java
java Server 5000    # terminal 1
java Server 5001    # terminal 2
java Server 5002    # terminal 3
java Client         # interact with the cluster
```

The legacy commands are retained for historical reference. The v2 test suite targets the modular implementation.

---

**Author:** Parth Gupta
