package jraft.sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Seed-reproducible workload runner. Use --seed N or --seeds COUNT. */
public final class ChaosTest {
    static final int CLIENTS = 3;
    static final int OPERATIONS_PER_CLIENT = 40;
    /** Faults run for at most this long; then the cluster is healed so remaining ops can finish. */
    private static final int FAULT_TICKS = 2_000;
    private static final int RECOVERY_TICKS = 2_000;
    /** After healing, a stable cluster must have a leader within this many ticks. */
    private static final int LEADER_WAIT_TICKS = 500;
    /** Tiny threshold and chunks so every seed compacts, and lagging nodes catch up by InstallSnapshot. */
    static final int SNAPSHOT_THRESHOLD = 8;
    static final int SNAPSHOT_CHUNK_BYTES = 64;

    private ChaosTest() { }

    public static void main(String[] args) throws Exception {
        long firstSeed = 1;
        int seeds = 1;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--seed")) firstSeed = Long.parseLong(args[++i]);
            else if (args[i].equals("--seeds")) seeds = Integer.parseInt(args[++i]);
        }
        long taken = 0;
        long membershipChanges = 0;
        long leaderRemovals = 0;
        long installed = 0;
        int seedsWithInstall = 0;
        for (int i = 0; i < seeds; i++) {
            SimCluster cluster = runSeed(firstSeed + i, false);
            taken += cluster.snapshotsTaken();
            membershipChanges += cluster.membershipChanges();
            leaderRemovals += cluster.leaderRemovals();
            installed += cluster.snapshotsInstalled();
            if (cluster.snapshotsInstalled() > 0) seedsWithInstall++;
        }
        System.out.println("Chaos passed for " + seeds + " seed(s); snapshots taken " + taken
                + ", installed via InstallSnapshot " + installed + " (in " + seedsWithInstall + " seeds)"
                + ", membership changes " + membershipChanges + " (leader removed itself " + leaderRemovals + "x)");
    }

    public static void runSeed(long seed) throws Exception { runSeed(seed, false); }

    /**
     * @param unsafeLocalReads test-only negative control: serve GETs from the leader's local state
     *                         without ReadIndex. The checker is expected to catch stale reads.
     */
    public static SimCluster runSeed(long seed, boolean unsafeLocalReads) throws Exception {
        SimCluster cluster = SimCluster.chaos(seed, SNAPSHOT_THRESHOLD, SNAPSHOT_CHUNK_BYTES);
        cluster.setUnsafeLocalReads(unsafeLocalReads);
        cluster.setHistorySeed(seed);
        List<Clerk> clerks = new ArrayList<>();
        for (int c = 1; c <= CLIENTS; c++) clerks.add(new Clerk(c, cluster, seed * 1_000 + c, OPERATIONS_PER_CLIENT));
        try {
            for (int t = 0; t < FAULT_TICKS && !allDone(clerks); t++) cluster.tick();
            cluster.finishFaults();
            for (int t = 0; t < RECOVERY_TICKS && !allDone(clerks); t++) cluster.tick();
            if (!allDone(clerks)) {
                throw new IllegalStateException("clients did not finish after the cluster healed (liveness) at tick "
                        + cluster.clock().now() + " nodes=" + cluster.describeNodes());
            }
            cluster.runTicks(60);
            // A leader may have just stepped down (removed by the nemesis) or an election may be in
            // progress at this exact tick, so wait a bounded time for one instead of sampling a
            // single instant (BUGS.md 2026-11-22, seed 5533). Election timeouts are 11-19 ticks.
            for (int t = 0; t < LEADER_WAIT_TICKS && cluster.configuration() == null; t++) cluster.runTicks(1);
            // Members of the final configuration must agree on the state (removed servers may lag).
            if (cluster.configuration() == null) {
                throw new IllegalStateException("no leader " + LEADER_WAIT_TICKS + " ticks after healing: "
                        + cluster.describeNodes());
            }
            cluster.runTicks(60);   // let followers of a just-elected leader catch up
            List<Map<String, String>> states = new ArrayList<>();
            cluster.memberStateMachines().forEach(machine -> states.add(machine.snapshotView()));
            if (states.size() < 3 || states.stream().distinct().count() != 1) {
                throw new IllegalStateException("replicas diverged (config " + cluster.configuration() + "): " + states);
            }
            LinearizabilityChecker.Result result = LinearizabilityChecker.check(cluster.history().operations());
            if (!result.linearizable()) {
                throw new IllegalStateException("history is NOT linearizable for key " + result.key()
                        + ": " + result.keyHistory() + "; history file " + cluster.history().path()
                        + " (make check-history FILE=" + cluster.history().path() + " for the visualization)");
            }
            return cluster;
        } catch (RuntimeException failure) {
            throw new IllegalStateException("seed " + seed + " failed. Reproduce: make chaos-one SEED=" + seed,
                    failure);
        }
    }

    private static boolean allDone(List<Clerk> clerks) { return clerks.stream().allMatch(Clerk::done); }
}
