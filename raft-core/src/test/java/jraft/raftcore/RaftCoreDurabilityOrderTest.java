package jraft.raftcore;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for BUGS.md 2026-11-22 "durable commitIndex ahead of the durable log": the order of
 * outputs a follower emits for an AppendEntries that both changes its term and advances commit.
 *  - the new term is persisted BEFORE the entries of that term are appended, and
 *  - the new commitIndex is persisted only AFTER the entries it covers.
 */
class RaftCoreDurabilityOrderTest {
    private static int position(List<Output> outputs, Class<?> type, int from) {
        for (int i = from; i < outputs.size(); i++) if (type.isInstance(outputs.get(i))) return i;
        return -1;
    }

    @Test
    void termIsPersistedBeforeAppendAndCommitAfterIt() {
        RaftCore follower = new RaftCore(2, List.of(1, 3), 10, 2);
        LogEntry entry = new LogEntry(1, 1, new byte[]{42});
        List<Output> outputs = follower.step(1, new Message.AppendRequest(1, 1, 0, 0, List.of(entry), 1, 0));

        int termPersist = position(outputs, Output.PersistHardState.class, 0);
        int append = position(outputs, Output.AppendToLog.class, 0);
        int commitPersist = position(outputs, Output.PersistHardState.class, append + 1);
        int send = position(outputs, Output.Send.class, 0);

        assertThat(termPersist).as("term persisted before append: %s", outputs).isLessThan(append);
        assertThat(outputs.get(termPersist)).isEqualTo(new Output.PersistHardState(1, null, 0));
        assertThat(commitPersist).as("commit persisted after append: %s", outputs).isGreaterThan(append);
        assertThat(outputs.get(commitPersist)).isEqualTo(new Output.PersistHardState(1, null, 1));
        assertThat(send).as("reply only after everything is persisted").isGreaterThan(commitPersist);
    }

    @Test
    void noHardStateWriteCoversEntriesThatComeLater() {
        RaftCore follower = new RaftCore(2, List.of(1, 3), 10, 2);
        follower.step(1, new Message.AppendRequest(1, 1, 0, 0, List.of(new LogEntry(1, 1, new byte[]{1})), 0, 0));
        List<Output> outputs = follower.step(1, new Message.AppendRequest(1, 1, 1, 1,
                List.of(new LogEntry(2, 1, new byte[]{2}), new LogEntry(3, 1, new byte[]{3})), 3, 0));
        long appendedThrough = 1;
        for (Output output : outputs) {
            if (output instanceof Output.AppendToLog append) appendedThrough = append.entries().getLast().index();
            if (output instanceof Output.PersistHardState state) {
                assertThat(state.commitIndex()).as("commitIndex %s persisted before entries through it: %s",
                        state.commitIndex(), outputs).isLessThanOrEqualTo(appendedThrough);
            }
        }
        assertThat(follower.commitIndex()).isEqualTo(3);
    }
}
