package jraft.server;

import static org.assertj.core.api.Assertions.assertThat;

import jraft.sim.LinearizabilityChecker;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Short real-TCP chaos run in `make test`; `make real-chaos` runs longer and more seeds. */
class RealNetworkChaosTest {
    @Test
    void historyUnderPartitionsLossAndKillsIsLinearizable() throws Exception {
        RealNetworkChaos.Outcome outcome = RealNetworkChaos.run(1, 6_000, 3, 4);   // throws if not linearizable
        assertThat(outcome.operations()).isGreaterThan(100);
        assertThat(outcome.faults()).isGreaterThan(5);
        assertThat(Files.readAllLines(outcome.history())).hasSize(outcome.operations());
    }

    /** Negative control: the same checker rejects a history with a read of a value nobody wrote. */
    @Test
    void theCheckerRejectsAStaleOrInventedRead() {
        List<LinearizabilityChecker.Operation> history = new ArrayList<>();
        history.add(new LinearizabilityChecker.Operation(1, "put", "k0", "a", null, 1, 2));
        history.add(new LinearizabilityChecker.Operation(2, "put", "k0", "b", null, 3, 4));
        history.add(new LinearizabilityChecker.Operation(1, "get", "k0", null, "a", 5, 6));   // stale: b was acknowledged
        assertThat(LinearizabilityChecker.check(history).linearizable()).isFalse();
    }
}
