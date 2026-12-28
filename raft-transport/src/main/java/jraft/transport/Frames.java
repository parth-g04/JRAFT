package jraft.transport;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;

/**
 * Length-prefixed framing on a TCP stream: {@code [length:4][payload]}. TCP is a byte stream, so
 * without a length prefix a reader cannot tell where one message ends and the next begins.
 */
public final class Frames {
    /** 64 MB: larger than any AppendEntries batch or snapshot chunk we send. */
    public static final int MAX_FRAME_BYTES = 64 << 20;

    private Frames() { }

    public static void write(DataOutputStream out, byte[] payload) throws IOException {
        out.writeInt(payload.length);
        out.write(payload);
    }

    /** Reads one frame; throws EOFException at a clean end of stream. */
    public static byte[] read(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > MAX_FRAME_BYTES) throw new IOException("invalid frame length " + length);
        byte[] payload = new byte[length];
        in.readFully(payload);
        return payload;
    }

    static boolean isEof(IOException error) { return error instanceof EOFException; }
}
