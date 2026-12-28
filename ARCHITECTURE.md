# J-Raft architecture

## 1. Consensus and drivers

The TCP deployment runs a single replicated key-value store. A separate deterministic simulator runs either one store or a controller and several shard groups. Both execute the same Java consensus code.

```mermaid
flowchart LR
    C[KvClient] --> S[KvServer event loop]
    S --> R[RaftCore]
    R -->|ordered outputs| S
    S --> F[FileStorage]
    S --> T[TcpTransport]
    S --> K[KvStateMachine]
    N[SimNode or GroupNode] --> R
    N --> D[SimDisk]
    N --> W[SimNetwork]
```

Each node owns its own core. A tick advances logical time. Messages and proposals return ordered effects. Only the driver touches files, timers or sockets. This separation lets a simulator interrupt execution between two storage calls.

A voter with no recent leader contact starts PreVote before increasing its term. Candidates need a majority of voters. A voter checks the candidate's last term and index and persists its choice before replying. The leader appends a no-op. Followers check the preceding index and term, reject mismatches with conflict information and replace conflicting uncommitted suffixes. The leader counts replicas to commit a current-term entry. Earlier entries commit with it. Application runs in index order.

The core supports one membership change at a time. A learner receives entries without voting. Once caught up it can be promoted. Quorums use the latest appended configuration, and a removed leader steps down on commitment. The simulator exercises these transitions. The TCP process starts with a supplied peer list and has no public reconfiguration command.

## 2. Storage and recovery

FileStorage writes segmented, CRC32-protected records. A new term must be durable before entries from that term. Any WAL changes must be flushed before persisting a commit index that depends on them. KvServer also flushes before sending Raft messages or applying entries. A write response follows committed application. GroupCommitStorage is a separate batching experiment.

On restart the server restores a snapshot, checks recovered term and index bounds, and replays the committed portion of the contiguous log suffix. Recovery truncates at a bad record and discards later segments. This assumes a torn tail. Independent disk corruption requires separate recovery procedures.

A local snapshot captures applied state, client sessions and the configuration at the boundary. The driver saves it before removing covered WAL segments. A lagging follower receives chunks with offsets and can request a resend. It retains the suffix only if the boundary term matches. Snapshot and hard-state writers force temporary files and try atomic replacement with a fallback. Power-loss guarantees depend on filesystem behavior.

## 3. Client operations

KvClient follows leader hints and retries the same client ID and sequence until its deadline. Use a unique ID and one outstanding request per client. Sessions remember the latest write result and suppress older or repeated writes. Reusing an ID after losing its counter can suppress a new operation.

GET uses ReadIndex. The leader records a barrier and sends a fresh round to confirm leadership with a voter majority. Before committing in its own term it waits through its last log index, including the no-op. The applied index must reach the barrier. A partitioned leader therefore cannot complete a new read alone.

## 4. Simulated migration

The controller orders Join, Leave, Move and Query operations. Groups advance one configuration at a time and apply each transition through their own logs. Their log indexes are independent.

1. The old owner freezes a moving shard in BEPULLING. The destination enters PULLING and rejects requests for it.
2. The destination pulls values and per-shard sessions. Committed insertion changes its state to GCING, which permits requests.
3. The previous owner logs deletion. The destination logs completion and returns to SERVING. Configuration numbers guard against stale transfers.

Unmoved shards can continue serving. Loss of an owner quorum can stall migration. The TCP benchmark hashes keys to independent clusters and never runs this controller.

## 5. Verification and operation

Simulated network delays, message loss, duplication, partitions and crash points test retry and recovery paths. The Java checker searches for a legal sequential history per key that respects real-time precedence. Negative controls exercise stale reads. Go tests cross-check selected histories with Porcupine. These checks cover observed single-key operations and give no multi-key transaction guarantee.

The TCP harness starts three nodes in one JVM with file-backed storage and directed proxies. Closing a node without a final flush approximates a crash. Container SIGKILL is a separate experiment. See [decisions](docs/DECISIONS.md) for trade-offs and [results](docs/RESULTS.md) for workload details.
