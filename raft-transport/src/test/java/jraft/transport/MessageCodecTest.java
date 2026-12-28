package jraft.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jraft.raftcore.Configuration;
import jraft.raftcore.LogEntry;
import jraft.raftcore.Message;
import java.util.List;
import org.junit.jupiter.api.Test;

class MessageCodecTest {
    static final List<Message> EVERY_TYPE = List.of(
            new Message.PreVoteRequest(3, 1, 10, 2),
            new Message.PreVoteReply(3, 4, true),
            new Message.VoteRequest(4, 2, 11, 3),
            new Message.VoteReply(4, false),
            new Message.AppendRequest(5, 1, 7, 2, List.of(new LogEntry(8, 5, new byte[]{1, 2}),
                    LogEntry.config(9, 5, Configuration.ofVoters(List.of(1, 2, 3)))), 8, 12),
            new Message.AppendRequest(5, 1, 7, 2, List.of(), 7),
            new Message.AppendReply(5, true, 9, 0, 0, 12),
            new Message.AppendReply(5, false, 0, 4, 2, 0),
            new Message.InstallSnapshotRequest(6, 1, 100, 5, 256, new byte[]{9, 8, 7}, true, 3,
                    Configuration.ofVoters(List.of(1, 2, 3))),
            new Message.InstallSnapshotRequest(6, 1, 100, 5, 0, new byte[0], false, 0),
            new Message.InstallSnapshotReply(6, 100, 259, true, 3));

    @Test
    void everyMessageTypeRoundTrips() {
        for (Message message : EVERY_TYPE) {
            Message decoded = MessageCodec.decode(MessageCodec.encode(message));
            if (message instanceof Message.AppendRequest append) {
                Message.AppendRequest copy = (Message.AppendRequest) decoded;
                assertThat(copy.term()).isEqualTo(append.term());
                assertThat(copy.leaderCommit()).isEqualTo(append.leaderCommit());
                assertThat(copy.readRound()).isEqualTo(append.readRound());
                assertThat(copy.entries()).hasSize(append.entries().size());
                for (int i = 0; i < append.entries().size(); i++) {
                    assertThat(copy.entries().get(i).index()).isEqualTo(append.entries().get(i).index());
                    assertThat(copy.entries().get(i).type()).isEqualTo(append.entries().get(i).type());
                    assertThat(copy.entries().get(i).command()).isEqualTo(append.entries().get(i).command());
                }
            } else {
                assertThat(decoded).as(message.toString()).isEqualTo(message);
            }
        }
    }

    @Test
    void rejectsAnotherProtocolVersion() {
        byte[] bytes = MessageCodec.encode(new Message.VoteReply(1, true));
        bytes[0] = 2;
        assertThatThrownBy(() -> MessageCodec.decode(bytes)).hasMessageContaining("version");
    }

    @Test
    void rejectsTruncatedAndTrailingBytes() {
        byte[] bytes = MessageCodec.encode(new Message.VoteRequest(1, 1, 1, 1));
        assertThatThrownBy(() -> MessageCodec.decode(java.util.Arrays.copyOf(bytes, bytes.length - 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MessageCodec.decode(java.util.Arrays.copyOf(bytes, bytes.length + 1)))
                .hasMessageContaining("trailing");
    }

    @Test
    void rejectsAbsurdLengthsWithoutAllocating() {
        byte[] bytes = MessageCodec.encode(new Message.AppendRequest(1, 1, 0, 0, List.of(new LogEntry(1, 1, new byte[4])), 0));
        // corrupt the command length (last 8 bytes = length:4 + 4 payload bytes)
        bytes[bytes.length - 8] = 0x7f;
        assertThatThrownBy(() -> MessageCodec.decode(bytes)).isInstanceOf(IllegalArgumentException.class);
    }
}
