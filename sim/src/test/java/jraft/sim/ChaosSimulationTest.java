package jraft.sim;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ChaosSimulationTest {
    @Test
    void representativeSeedsAreLinearizableAndReplicasConverge() throws Exception {
        for (long seed = 1; seed <= 10; seed++) ChaosTest.runSeed(seed);
    }

    @Test
    void regressionSeed81KeepsClusterAvailableAfterRestartAndPartition() throws Exception {
        ChaosTest.runSeed(81);
    }

    @Test
    void seed22IsLinearizableWithReadIndex() throws Exception {
        ChaosTest.runSeed(22);
    }

    @Test
    void seed22WithoutReadIndexIsCaughtByTheChecker() {
        // Negative control: the same seed with reads served from local state must be flagged.
        assertThatThrownBy(() -> ChaosTest.runSeed(22, true))
                .hasMessageContaining("Reproduce: make chaos-one SEED=22")
                .rootCause().hasMessageContaining("NOT linearizable");
    }

    /** BUGS.md 2026-11-22: crash points found a durable commitIndex ahead of the durable log. */
    @Test
    void regressionCrashPointSeedsRecoverWithoutLosingCommittedEntries() throws Exception {
        for (long seed : new long[]{244, 275, 280, 307, 328, 509, 522, 552, 984}) ChaosTest.runSeed(seed);
    }

    /** BUGS.md 2026-11-22: crash points found log entries durable before their term. */
    @Test
    void regressionTermPersistedBeforeEntriesOfThatTerm() throws Exception {
        for (long seed : new long[]{570, 1051, 1098, 2596}) ChaosTest.runSeed(seed);
    }

    /** BUGS.md 2026-11-22: the oracle sampled "is there a leader" at one tick during an election. */
    @Test
    void regressionSeed5533WaitsForALeaderAfterHealing() throws Exception {
        ChaosTest.runSeed(5533);
    }
}
