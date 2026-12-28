package jraft.server;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.concurrent.TimeUnit;

/**
 * Micrometer meters of one KV node (ARCHITECTURE.md section 8). The event-loop thread publishes
 * a few volatile numbers after each step; gauges read them from the scrape thread, so a scrape
 * never touches RaftCore (which is single-threaded). raft_fsync_seconds is recorded by FileStorage.
 * Names use Micrometer's dotted style; the Prometheus registry renders them as raft_term,
 * raft_is_leader, raft_commit_index, raft_apply_lag, raft_elections_total, kv_ops_total and
 * kv_op_latency_seconds (the names in ARCHITECTURE.md section 8).
 */
final class NodeMetrics {
    private final MeterRegistry registry;
    private final String node;
    private final Counter elections;
    private final Timer opLatency;
    volatile long term;
    volatile long commitIndex;
    volatile long lastApplied;
    volatile boolean leader;

    NodeMetrics(MeterRegistry registry, int nodeId) {
        this.registry = registry;
        this.node = String.valueOf(nodeId);
        Gauge.builder("raft.term", this, m -> m.term).tag("node", node).description("current Raft term").register(registry);
        Gauge.builder("raft.is.leader", this, m -> m.leader ? 1 : 0).tag("node", node).register(registry);
        Gauge.builder("raft.commit.index", this, m -> m.commitIndex).tag("node", node).register(registry);
        Gauge.builder("raft.apply.lag", this, m -> m.commitIndex - m.lastApplied).tag("node", node)
                .description("committed but not yet applied entries").register(registry);
        elections = Counter.builder("raft.elections").tag("node", node)
                .description("elections this node started").register(registry);
        opLatency = Timer.builder("kv.op.latency").tag("node", node)
                .description("server-side time from request arrival to reply").publishPercentileHistogram()
                .register(registry);
    }

    void electionStarted() { elections.increment(); }

    void operation(String op, String status, long nanos) {
        Counter.builder("kv.ops").tag("node", node).tag("op", op).tag("status", status).register(registry).increment();
        opLatency.record(nanos, TimeUnit.NANOSECONDS);
    }
}
