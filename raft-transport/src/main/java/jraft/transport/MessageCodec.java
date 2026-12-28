package jraft.transport;

import jraft.raftcore.Configuration;
import jraft.raftcore.LogEntry;
import jraft.raftcore.Message;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Binary encoding of Raft RPCs (ARCHITECTURE.md section 3): {@code [version:1][type:1][fields...]}.
 * Fields are written with DataOutputStream (big-endian). A different version byte is rejected, so
 * two incompatible builds never misread each other's messages; they just stop talking.
 */
public final class MessageCodec {
    public static final int VERSION = 1;
    /** Refuse absurd sizes from a corrupt or hostile peer before allocating memory. */
    static final int MAX_ITEMS = 1_000_000;

    private static final int PRE_VOTE_REQUEST = 1, PRE_VOTE_REPLY = 2, VOTE_REQUEST = 3, VOTE_REPLY = 4,
            APPEND_REQUEST = 5, APPEND_REPLY = 6, INSTALL_SNAPSHOT_REQUEST = 7, INSTALL_SNAPSHOT_REPLY = 8;

    private MessageCodec() { }

    public static byte[] encode(Message message) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(VERSION);
            switch (message) {
                case Message.PreVoteRequest m -> {
                    out.writeByte(PRE_VOTE_REQUEST);
                    out.writeLong(m.term()); out.writeInt(m.candidateId()); out.writeLong(m.lastLogIndex()); out.writeLong(m.lastLogTerm());
                }
                case Message.PreVoteReply m -> {
                    out.writeByte(PRE_VOTE_REPLY);
                    out.writeLong(m.term()); out.writeLong(m.prospectiveTerm()); out.writeBoolean(m.granted());
                }
                case Message.VoteRequest m -> {
                    out.writeByte(VOTE_REQUEST);
                    out.writeLong(m.term()); out.writeInt(m.candidateId()); out.writeLong(m.lastLogIndex()); out.writeLong(m.lastLogTerm());
                }
                case Message.VoteReply m -> {
                    out.writeByte(VOTE_REPLY);
                    out.writeLong(m.term()); out.writeBoolean(m.granted());
                }
                case Message.AppendRequest m -> {
                    out.writeByte(APPEND_REQUEST);
                    out.writeLong(m.term()); out.writeInt(m.leaderId()); out.writeLong(m.previousIndex());
                    out.writeLong(m.previousTerm()); out.writeLong(m.leaderCommit()); out.writeLong(m.readRound());
                    out.writeInt(m.entries().size());
                    for (LogEntry entry : m.entries()) {
                        out.writeLong(entry.index()); out.writeLong(entry.term());
                        out.writeByte(entry.type().ordinal());
                        writeBytes(out, entry.command());
                    }
                }
                case Message.AppendReply m -> {
                    out.writeByte(APPEND_REPLY);
                    out.writeLong(m.term()); out.writeBoolean(m.success()); out.writeLong(m.matchIndex());
                    out.writeLong(m.conflictIndex()); out.writeLong(m.conflictTerm()); out.writeLong(m.readRound());
                }
                case Message.InstallSnapshotRequest m -> {
                    out.writeByte(INSTALL_SNAPSHOT_REQUEST);
                    out.writeLong(m.term()); out.writeInt(m.leaderId()); out.writeLong(m.lastIncludedIndex());
                    out.writeLong(m.lastIncludedTerm()); out.writeLong(m.offset()); writeBytes(out, m.data());
                    out.writeBoolean(m.done()); out.writeLong(m.readRound());
                    out.writeBoolean(m.configuration() != null);
                    if (m.configuration() != null) writeBytes(out, m.configuration().encode());
                }
                case Message.InstallSnapshotReply m -> {
                    out.writeByte(INSTALL_SNAPSHOT_REPLY);
                    out.writeLong(m.term()); out.writeLong(m.lastIncludedIndex()); out.writeLong(m.nextOffset());
                    out.writeBoolean(m.installed()); out.writeLong(m.readRound());
                }
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static Message decode(byte[] frame) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(frame));
            int version = in.readUnsignedByte();
            if (version != VERSION) throw new IOException("unsupported message version " + version);
            int type = in.readUnsignedByte();
            Message message = switch (type) {
                case PRE_VOTE_REQUEST -> new Message.PreVoteRequest(in.readLong(), in.readInt(), in.readLong(), in.readLong());
                case PRE_VOTE_REPLY -> new Message.PreVoteReply(in.readLong(), in.readLong(), in.readBoolean());
                case VOTE_REQUEST -> new Message.VoteRequest(in.readLong(), in.readInt(), in.readLong(), in.readLong());
                case VOTE_REPLY -> new Message.VoteReply(in.readLong(), in.readBoolean());
                case APPEND_REQUEST -> {
                    long term = in.readLong(); int leader = in.readInt(); long previousIndex = in.readLong();
                    long previousTerm = in.readLong(); long leaderCommit = in.readLong(); long readRound = in.readLong();
                    int count = checkedCount(in.readInt());
                    List<LogEntry> entries = new ArrayList<>(Math.min(count, 1024));
                    for (int i = 0; i < count; i++) {
                        long index = in.readLong(); long entryTerm = in.readLong(); int kind = in.readUnsignedByte();
                        if (kind >= LogEntry.Type.values().length) throw new IOException("unknown entry type " + kind);
                        entries.add(new LogEntry(index, entryTerm, readBytes(in), LogEntry.Type.values()[kind]));
                    }
                    yield new Message.AppendRequest(term, leader, previousIndex, previousTerm, entries, leaderCommit, readRound);
                }
                case APPEND_REPLY -> new Message.AppendReply(in.readLong(), in.readBoolean(), in.readLong(),
                        in.readLong(), in.readLong(), in.readLong());
                case INSTALL_SNAPSHOT_REQUEST -> {
                    long term = in.readLong(); int leader = in.readInt(); long index = in.readLong();
                    long snapshotTerm = in.readLong(); long offset = in.readLong(); byte[] data = readBytes(in);
                    boolean done = in.readBoolean(); long readRound = in.readLong();
                    Configuration configuration = in.readBoolean() ? Configuration.decode(readBytes(in)) : null;
                    yield new Message.InstallSnapshotRequest(term, leader, index, snapshotTerm, offset, data, done,
                            readRound, configuration);
                }
                case INSTALL_SNAPSHOT_REPLY -> new Message.InstallSnapshotReply(in.readLong(), in.readLong(),
                        in.readLong(), in.readBoolean(), in.readLong());
                default -> throw new IOException("unknown message type " + type);
            };
            if (in.available() != 0) throw new IOException("trailing bytes after message type " + type);
            return message;
        } catch (IOException | RuntimeException malformed) {
            throw new IllegalArgumentException("invalid Raft message: " + malformed.getMessage(), malformed);
        }
    }

    private static int checkedCount(int count) throws IOException {
        if (count < 0 || count > MAX_ITEMS) throw new IOException("invalid count " + count);
        return count;
    }

    static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static byte[] readBytes(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) throw new IOException("invalid byte length " + length);
        return in.readNBytes(length);
    }
}
