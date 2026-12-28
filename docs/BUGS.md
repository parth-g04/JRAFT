# Bug diary

Record each simulation-discovered bug and its regression test here.

## Entry template

- Date:
- Symptom:
- How found (include seed and `Reproduce: make chaos-one SEED=<n>` when applicable):
- Root cause:
- Fix:
- Regression test:

## 2026-11-15 — Seed 81 stalls elections after a restart

- Symptom: a three-node simulated cluster stopped completing a client write after a node restart and short partition.
- How found: 500-seed Phase 3 chaos run. Failure output: `Reproduce: make chaos-one SEED=81`.
- Root cause: PreVote replies were counted only when the responder's current term exactly matched the candidate's. A healthy peer can be behind the candidate's term and still grant the matching prospective-term request, so the equality check discarded a valid vote and blocked a majority.
- Fix: include the requested prospective term in `PreVoteReply`; count grants correlated to the active prospective term when the responder is not ahead.
- Regression test: `RaftCoreTest.prevoteReplyFromPeerOnAnOlderTermCountsForMatchingRound` and `ChaosSimulationTest.regressionSeed81KeepsClusterAvailableAfterRestartAndPartition`.

## 2026-11-15 — Group commit never actually grouped writes

- Symptom: with a 1–5 ms group-commit window, two appends issued inside the same window still produced two fsyncs, and the second waited for a second full window.
- How found: rewriting the group-commit benchmark to use concurrent writers (the old benchmark flushed after every batch from one thread, which hid the problem).
- Root cause: `GroupCommitStorage.scheduleIfNeeded` copied `pending` into the batch when the window *opened*. Entries appended while the window was open were left for the next batch.
- Fix: the scheduled commit drains `pending` when the window *closes*, so every entry appended during the window shares one `force(true)`.
- Regression test: `GroupCommitStorageTest.appendsInsideTheSameWindowShareOneFsync`.

## 2026-11-15 — WAL recovery looked broken because `LogEntry` equality compared array references

- Symptom: `FileStorageTest` failed with "expected LogEntry[index=1, term=1, ...] but was LogEntry[index=1, term=1, ...]" even though the recovered bytes were identical.
- How found: running `gradle test` for the first time (the Phase 3 tests had only been run as ad-hoc smoke checks).
- Root cause: `LogEntry` is a record holding `byte[] command`. A record's generated `equals`/`hashCode` compare arrays by reference, so a recovered entry never equals the written one.
- Fix: `LogEntry` overrides `equals`, `hashCode` and `toString` using `Arrays.equals/hashCode/toString`. No Raft logic compared entries, so behaviour is unchanged.
- Regression test: all `FileStorageTest` recovery tests.

## 2026-11-15 — CI red since Phase 1 (build + test harness issues)

- Symptom: GitHub Actions `make test` failed on every push; locally the build could not start.
- How found: reproducing CI locally.
- Root causes (four independent problems):
  1. Gradle 9 no longer adds `junit-platform-launcher` to test runtime, so every test task failed with "Failed to load JUnit Platform".
  2. `RaftCoreTest.appendConflictReportsFirstIndexOfConflictingTerm` sent `prevLogIndex=0`, which always matches, so the follower correctly accepted it and no conflict hint was produced. The test was wrong, not `RaftCore`.
  3. `FileStorageTest` contained a copy-pasted duplicate method, so it did not compile.
  4. `PorcupineCheckerIntegrationTest` resolved `tools/porcupine-check` relative to `sim/` (Gradle's test working directory). It is skipped without Go, so it only failed in CI.
- Fix: JUnit BOM + launcher in the root build; corrected the test to send a mismatching `prevLogIndex/prevLogTerm`; removed the duplicate; Gradle passes `jraft.repoRoot` to the sim tests; CI runs `go mod tidy && go test` for the checker; Gradle wrapper pinned so CI and local builds use the same version. Also dropped the strict JDK-21 toolchain (it failed on machines with only JDK 17/25) in favour of `options.release = 21`.
- Regression test: `make test` in CI.

## 2026-11-15 — Simulator could not detect stale reads (test-harness bug)

- Symptom: none visible. That was the problem. Every seed passed regardless of how reads were served.
- How found: designing the Phase 4 stale-leader test.
- Root cause: the Phase 2/3 harness sent every GET through the Raft log, and the client took its answer from *any* replica's state machine (`SimCluster.result` scanned all nodes) instead of from the server it talked to. An old leader could never hand a stale value to a client, so the checker had nothing to catch.
- Fix: a real client/server path (`ClientRequest`/`ClientReply` over a seeded, fault-injecting client channel that ignores partitions, so clients can reach an isolated old leader). Clients only see what the contacted server replies; every seed is checked by the in-process `LinearizabilityChecker`.
- Regression test: negative controls that serve GETs from local state without ReadIndex and require the checker to fail: `ClientScenarioTest.withoutReadIndexTheSameScenarioReturnsStaleDataAndTheCheckerCatchesIt`, `ChaosSimulationTest.seed22WithoutReadIndexIsCaughtByTheChecker` (seed 34 until the Phase 6 nemesis changed the schedule), and `PorcupineCheckerIntegrationTest.porcupineAlsoFlagsTheStaleReadHistory` (CI).

## 2026-11-15: Follower could commit entries it had not verified (latent)

- Symptom: none in practice so far. Found by code review while adding bounded AppendEntries batches for Phase 5.
- How found: writing `RaftCoreSnapshotTest.followerCommitsOnlyEntriesVerifiedByThisRequest`.
- Root cause: on a successful AppendEntries the follower set `commitIndex = min(leaderCommit, lastLogIndex)`. Raft (Figure 2) says `min(leaderCommit, index of last new entry)`. Entries after the request's last entry were never checked against the leader's log in that request and may be a stale suffix from an old term. Committing them would apply entries the cluster never committed. It stayed hidden because the leader always sent its entire log suffix, so the two values were equal. Once a leader sends bounded batches (or a delayed short request arrives), they differ.
- Fix: commit at most `previousIndex + entries.size()` (the last index this request verified).
- Regression test: `RaftCoreSnapshotTest.followerCommitsOnlyEntriesVerifiedByThisRequest` (fails with the old rule: commits 3 instead of 1).

## 2026-11-15: AppendEntries ping-pong multiplied messages without bound

- Symptom: after adding two more server processes and membership changes, some chaos seeds took 17-71 s instead of ~0.2 s, with a normal number of ticks. Stack samples showed all the time in `SimNetwork.drainDue`: the in-flight message queue kept growing.
- How found: Phase 6 chaos run (100 seeds did not finish in 10 minutes); profiled seed 21.
- Root cause: the leader answered *every* AppendReply with another AppendEntries, even when the follower was fully caught up. Each heartbeat therefore started a request/reply chain that never ended, the number of chains grew with every heartbeat, and each duplicated message (duplication storms) forked yet another permanent chain. It existed since Phase 1. It was hidden by the shorter runs and smaller clusters of earlier phases, but already cost time: 500 seeds took 3.5 min in Phase 5.
- Fix: after a successful reply, send more only if the follower's nextIndex is still within the leader's log; after a rejection, always retry (backtracking). Heartbeats and ReadIndex rounds still go out on their own schedule.
- Regression test: whole chaos suite; 500 seeds now run in 50 s with more nodes and more work (no seed over a few hundred ms).

## 2026-11-22 — Durable commitIndex ahead of the durable log (found by crash points)

- Symptom: after a crash and restart, a node refused to start (`invalid recovered hard state`, seeds 244, 275, 280, 307, 328, 509, 522, 984). Worse, in seed 552 it started, believed *stale* entries were committed, and the leader later hit `leader attempted to overwrite a committed entry`. That is a safety violation: a replica would apply entries that were never committed.
- How found: the simulator could only crash a node *between* steps, so any ordering mistake *inside* one step was invisible. A new nemesis fault, **crash points** (`SimDisk.armCrash(n)`), kills the node at its n-th storage call, i.e. half-way through executing a step's outputs. At the same time, `SimDisk` was made faithful to the `Storage` contract: hard state is durable when `persistHardState` returns (as `FileStorage`'s write-temp + fsync + rename is), not at the next WAL flush. The old SimDisk made hard state and WAL durable *together*, which hid the bug. First sweep: 9 of 1,000 seeds failed. `Reproduce: make chaos-one SEED=552`.
- Root cause: two orderings let `commitIndex` reach disk before the entries it covers.
  1. Drivers (`SimNode`, `GroupNode`, `StorageOutputHandler`) wrote `hardstate.bin` and *then* fsynced the WAL. A crash between the two left a durable commitIndex pointing past the durable log, or at an un-truncated old suffix.
  2. `RaftCore.onAppendRequest` placed the PersistHardState of a term change at position 0, *before* AppendToLog, carrying the already advanced commitIndex.
- Fix: drivers flush the WAL before writing hard state (documented as an ordering rule on `Storage`). `RaftCore` emits the term-change persist before the append (with the *old* commitIndex) and a separate persist of the new commitIndex *after* the append.
- Regression tests: `RaftCoreDurabilityOrderTest` (fails on the old code), `SimDiskTest.hardStateIsDurableWithoutWaitingForTheWalFlush`, `SimDiskTest.armedCrashPointThrowsBeforeTheNthCallHasAnyEffect`, `ChaosSimulationTest.regressionCrashPointSeedsRecoverWithoutLosingCommittedEntries`.

## 2026-11-22 — Fixing the above exposed the reverse ordering: entries durable before their term

- Symptom: `recovered log must be contiguous after the snapshot and not from a future term` (seeds 307, 328, 570, 1051, 1098, 2596 and 14 others in 3,000).
- How found: the same crash-point sweep, right after the first fix. My first fix moved the single PersistHardState *after* the append.
- Root cause: a follower that learns a new term T from an AppendEntries writes entries of term T. If the WAL is synced but the crash comes before the hard state with term T is written, the disk holds entries from a term the node has not durably seen. The original position-0 placement existed for exactly this reason. So the two requirements genuinely conflict for a single write.
- Fix: two writes. Persist the term change (old commitIndex) **before** the append, and the new commitIndex **after** it. 0 failures in seeds 1–5,000 afterwards.
- Lesson: an ordering "fix" needs the crash-point sweep re-run, not just the seed that found the bug.
- Regression tests: `RaftCoreDurabilityOrderTest.termIsPersistedBeforeAppendAndCommitAfterIt`, `ChaosSimulationTest.regressionTermPersistedBeforeEntriesOfThatTerm`.

## 2026-11-22 — Sharded oracle read the latest configuration from a lagging new leader (test-harness bug)

- Symptom: `shard 6 should be SERVING at 100 but is null` (seed 954) and `shard 8 is still held by 100` (seed 3603), only beyond the 500 seeds run so far.
- How found: sweeping sharded chaos seeds 1–5,000.
- Root cause: `ShardedChaosTest.settle()` took "the latest configuration" from whichever controller node was LEADER. A node that has just become leader has not yet applied the newest committed configuration (its state machine lags until its no-op commits). `settle()` therefore accepted config #4 while #5 was committed, the groups moved to #5 during the catch-up ticks, and the invariant check compared them against #4. The system was correct; the oracle was not.
- Fix: `committedLatest()` reads only from a leader whose whole log is committed and applied. `settle()` re-checks after the catch-up ticks and retries if the configuration changed meanwhile.
- Regression test: `ShardedChaosSimulationTest.regressionSettleUsesTheCommittedLatestConfiguration`.

## 2026-11-22 — Chaos oracle sampled "is there a leader?" at a single tick (test-harness bug)

- Symptom: `no leader after healing` (seed 5533 of 10,000).
- How found: sweeping chaos seeds 1–10,000.
- Root cause: after healing, the test waited a fixed 60 ticks and then required a leader at that exact tick. In seed 5533 an election was in progress at that moment; a leader appeared under 40 ticks later. Liveness was fine; the check was too strict.
- Fix: wait up to 500 ticks for a leader, then 60 more ticks for followers to catch up before comparing state machines.
- Regression test: `ChaosSimulationTest.regressionSeed5533WaitsForALeaderAfterHealing`.
