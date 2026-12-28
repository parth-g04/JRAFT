package jraft.server;

import jraft.sim.ClientReply;
import jraft.sim.ClientRequest;
import jraft.sim.KvCommand;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Client protocol bytes (ARCHITECTURE.md section 3), carried in {@link jraft.transport.Frames}:
 * request {@code [version:1][clientId:8][seq:8][op:1][key][hasValue:1][value]},
 * reply {@code [version:1][clientId:8][seq:8][status:1][hasValue:1][value][leaderHint:4, -1 = none]}.
 */
public final class ClientWire {
    public static final int VERSION = 1;

    private ClientWire() { }

    public static byte[] encode(ClientRequest request) {
        return write(out -> {
            out.writeLong(request.clientId());
            out.writeLong(request.sequence());
            out.writeByte(request.operation().ordinal());
            writeString(out, request.key());
            writeOptional(out, request.value());
        });
    }

    public static ClientRequest decodeRequest(byte[] bytes) {
        return read(bytes, in -> {
            long clientId = in.readLong();
            long sequence = in.readLong();
            int op = in.readUnsignedByte();
            if (op >= KvCommand.Operation.values().length) throw new IOException("unknown operation " + op);
            String key = readString(in);
            String value = readOptional(in);
            return new ClientRequest(clientId, sequence, KvCommand.Operation.values()[op], key, value);
        });
    }

    public static byte[] encode(ClientReply reply) {
        return write(out -> {
            out.writeLong(reply.clientId());
            out.writeLong(reply.sequence());
            out.writeByte(reply.status().ordinal());
            writeOptional(out, reply.value());
            out.writeInt(reply.leaderHint() == null ? -1 : reply.leaderHint());
        });
    }

    public static ClientReply decodeReply(byte[] bytes) {
        return read(bytes, in -> {
            long clientId = in.readLong();
            long sequence = in.readLong();
            int status = in.readUnsignedByte();
            if (status >= ClientReply.Status.values().length) throw new IOException("unknown status " + status);
            String value = readOptional(in);
            int hint = in.readInt();
            return new ClientReply(clientId, sequence, ClientReply.Status.values()[status], value, hint < 0 ? null : hint);
        });
    }

    // ---------------- helpers ----------------

    private interface Writer { void write(DataOutputStream out) throws IOException; }
    private interface Reader<T> { T read(DataInputStream in) throws IOException; }

    private static byte[] write(Writer writer) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(VERSION);
            writer.write(out);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static <T> T read(byte[] bytes, Reader<T> reader) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            int version = in.readUnsignedByte();
            if (version != VERSION) throw new IOException("unsupported client protocol version " + version);
            T value = reader.read(in);
            if (in.available() != 0) throw new IOException("trailing bytes");
            return value;
        } catch (IOException malformed) {
            throw new IllegalArgumentException("invalid client message: " + malformed.getMessage(), malformed);
        }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) throw new IOException("invalid string length " + length);
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }

    private static void writeOptional(DataOutputStream out, String value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) writeString(out, value);
    }

    private static String readOptional(DataInputStream in) throws IOException {
        return in.readBoolean() ? readString(in) : null;
    }
}
