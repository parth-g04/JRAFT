package jraft.transport;

import jraft.raftcore.Message;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Raft messages over TCP. One outbound connection per peer, owned by a sender thread that
 * (re)connects on demand; one reader thread per inbound connection. A frame payload is
 * {@code [fromId:4][MessageCodec bytes]}.
 *
 * Delivery is best effort, like the simulated network: if a peer is down or its queue is full,
 * the message is dropped. Raft already tolerates lost, duplicated and reordered messages (the
 * leader retries AppendEntries; elections retry on timeout), so the transport stays simple.
 * Messages are handed to {@code onMessage} on reader threads; the receiver must hand them to its
 * single event-loop thread (RaftCore is not thread-safe).
 */
public final class TcpTransport implements Transport, Closeable {
    private static final int QUEUE_CAPACITY = 4_096;
    private static final int CONNECT_TIMEOUT_MILLIS = 500;
    private static final long RECONNECT_BACKOFF_MILLIS = 50;

    private final int selfId;
    private final ServerSocket server;
    private final BiConsumer<Integer, Message> onMessage;
    private final Map<Integer, PeerLink> links = new TreeMap<>();
    private final Set<Socket> inbound = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /** @param listenPort 0 picks a free port (see {@link #port()}). */
    public TcpTransport(int selfId, int listenPort, Map<Integer, InetSocketAddress> peers,
                        BiConsumer<Integer, Message> onMessage) throws IOException {
        this.selfId = selfId;
        this.onMessage = onMessage;
        this.server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(listenPort));
        for (Map.Entry<Integer, InetSocketAddress> peer : new TreeMap<>(peers).entrySet()) {
            if (peer.getKey() != selfId) links.put(peer.getKey(), new PeerLink(peer.getKey(), peer.getValue()));
        }
        Thread acceptor = new Thread(this::acceptLoop, "raft-accept-" + selfId);
        acceptor.setDaemon(true);
        acceptor.start();
        links.values().forEach(PeerLink::start);
    }

    public int port() { return server.getLocalPort(); }

    @Override
    public void send(int peerId, Message message) {
        PeerLink link = links.get(peerId);
        if (link == null || closed) return;
        link.queue.offer(MessageCodec.encode(message));   // false = queue full: drop (Raft retries)
    }

    @Override
    public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { /* closing */ }
        links.values().forEach(PeerLink::close);
        for (Socket socket : List.copyOf(inbound)) closeQuietly(socket);
    }

    // ---------------- inbound ----------------

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket socket = server.accept();
                socket.setTcpNoDelay(true);
                inbound.add(socket);
                Thread reader = new Thread(() -> readLoop(socket), "raft-read-" + selfId);
                reader.setDaemon(true);
                reader.start();
            } catch (IOException error) {
                if (!closed) sleep(RECONNECT_BACKOFF_MILLIS);
            }
        }
    }

    private void readLoop(Socket socket) {
        try (socket; DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()))) {
            while (!closed) {
                byte[] frame = Frames.read(in);
                if (frame.length < 4) throw new IOException("frame too short");
                int from = ((frame[0] & 0xff) << 24) | ((frame[1] & 0xff) << 16) | ((frame[2] & 0xff) << 8) | (frame[3] & 0xff);
                byte[] body = new byte[frame.length - 4];
                System.arraycopy(frame, 4, body, 0, body.length);
                onMessage.accept(from, MessageCodec.decode(body));
            }
        } catch (IOException | IllegalArgumentException dropped) {
            // Peer closed, proxy cut the connection, or garbage arrived: drop the connection.
        } finally {
            inbound.remove(socket);
        }
    }

    // ---------------- outbound ----------------

    private final class PeerLink {
        final int peerId;
        final InetSocketAddress address;
        final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        final Thread thread;
        volatile Socket socket;

        PeerLink(int peerId, InetSocketAddress address) {
            this.peerId = peerId;
            this.address = address;
            this.thread = new Thread(this::run, "raft-send-" + selfId + "-to-" + peerId);
            thread.setDaemon(true);
        }

        void start() { thread.start(); }

        void run() {
            DataOutputStream out = null;
            while (!closed) {
                try {
                    byte[] message = queue.poll(100, TimeUnit.MILLISECONDS);
                    if (message == null) continue;
                    if (out == null) out = connect();
                    byte[] frame = new byte[4 + message.length];
                    frame[0] = (byte) (selfId >>> 24); frame[1] = (byte) (selfId >>> 16);
                    frame[2] = (byte) (selfId >>> 8); frame[3] = (byte) selfId;
                    System.arraycopy(message, 0, frame, 4, message.length);
                    Frames.write(out, frame);
                    if (queue.isEmpty()) out.flush();   // batch while more messages are waiting
                } catch (InterruptedException interrupted) {
                    return;
                } catch (IOException unreachable) {
                    // Peer down or link cut: forget the connection and what was queued for it.
                    closeQuietly(socket);
                    socket = null;
                    out = null;
                    List<byte[]> stale = new ArrayList<>();
                    queue.drainTo(stale);
                    sleep(RECONNECT_BACKOFF_MILLIS);
                }
            }
        }

        DataOutputStream connect() throws IOException {
            Socket fresh = new Socket();
            try {
                fresh.setTcpNoDelay(true);
                fresh.connect(new InetSocketAddress(address.getHostString(), address.getPort()), CONNECT_TIMEOUT_MILLIS);
            } catch (IOException | RuntimeException error) {
                closeQuietly(fresh);
                throw error instanceof IOException io ? io : new SocketException(error.getMessage());
            }
            socket = fresh;
            return new DataOutputStream(new BufferedOutputStream(fresh.getOutputStream(), 64 * 1024));
        }

        void close() {
            thread.interrupt();
            closeQuietly(socket);
        }
    }

    static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try { socket.close(); } catch (IOException ignored) { /* best effort */ }
    }

    static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
