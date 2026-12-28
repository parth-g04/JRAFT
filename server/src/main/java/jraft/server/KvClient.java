package jraft.server;

import jraft.sim.ClientReply;
import jraft.sim.ClientRequest;
import jraft.sim.HistoryRecorder;
import jraft.sim.KvCommand;
import jraft.transport.Frames;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Clerk over real TCP (the network twin of the simulator's Clerk). One outstanding operation;
 * every retry of it reuses the same (clientId, sequence) so the servers apply it at most once.
 * On WRONG_LEADER it follows the hint; on a timeout or a broken connection it tries the next
 * server. It retries until it gets an answer: a linearizability history may not contain an
 * operation whose outcome is unknown, so the workload only stops once everything completed.
 */
public final class KvClient implements Closeable {
    /** Shared time origin for histories recorded by several clients in one JVM. */
    private static final long ORIGIN_NANOS = System.nanoTime();

    public record Result(boolean found, String value, long latencyNanos, int attempts) { }

    private final long clientId;
    private final List<Integer> serverIds;
    private final Map<Integer, InetSocketAddress> servers;
    private final Map<Integer, Connection> connections = new TreeMap<>();
    private final HistoryRecorder history;
    private final int attemptTimeoutMillis;
    private long nextSequence;
    private int target;

    public KvClient(long clientId, Map<Integer, InetSocketAddress> servers, HistoryRecorder history, int attemptTimeoutMillis) {
        this.clientId = clientId;
        this.servers = new TreeMap<>(servers);
        this.serverIds = new ArrayList<>(this.servers.keySet());
        this.history = history;
        this.attemptTimeoutMillis = attemptTimeoutMillis;
        this.target = serverIds.get((int) (clientId % serverIds.size()));
    }

    public static long nowNanos() { return System.nanoTime() - ORIGIN_NANOS; }

    public Result get(String key) { return call(KvCommand.Operation.GET, key, null); }
    public Result put(String key, String value) { return call(KvCommand.Operation.PUT, key, value); }
    public Result append(String key, String value) { return call(KvCommand.Operation.APPEND, key, value); }

    /** Runs one operation to completion (retries forever, deadline aside). */
    public Result call(KvCommand.Operation operation, String key, String value) {
        ClientRequest request = new ClientRequest(clientId, ++nextSequence, operation, key, value);
        long call = nowNanos();
        long deadline = System.nanoTime() + 120_000_000_000L;
        for (int attempt = 1; System.nanoTime() < deadline; attempt++) {
            ClientReply reply = attempt(request);
            if (reply == null) {                                   // timeout or connection failure
                target = next(target);
                continue;
            }
            if (reply.status() == ClientReply.Status.WRONG_LEADER) {
                target = reply.leaderHint() != null && reply.leaderHint() != target && servers.containsKey(reply.leaderHint())
                        ? reply.leaderHint() : next(target);
                if (reply.leaderHint() == null) sleep(10);            // election in progress: back off a little
                continue;
            }
            long returned = nowNanos();
            boolean found = reply.status() == ClientReply.Status.OK;
            String output = found ? reply.value() : null;
            if (history != null) history.record(clientId, request.toCommand(), output, call, returned);
            return new Result(found, output, returned - call, attempt);
        }
        throw new IllegalStateException("client " + clientId + " got no answer for " + request + " within 120 s");
    }

    private ClientReply attempt(ClientRequest request) {
        try {
            Connection connection = connection(target);
            connection.send(request);
            long until = System.nanoTime() + attemptTimeoutMillis * 1_000_000L;
            while (true) {
                long left = (until - System.nanoTime()) / 1_000_000L;
                if (left <= 0) return null;
                ClientReply reply = connection.receive((int) Math.max(1, left));
                if (reply == null) return null;
                if (reply.sequence() == request.sequence()) return reply;   // else stale reply of an older retry
            }
        } catch (IOException | IllegalArgumentException broken) {
            Connection dead = connections.remove(target);
            if (dead != null) dead.close();
            sleep(20);
            return null;
        }
    }

    private Connection connection(int id) throws IOException {
        Connection existing = connections.get(id);
        if (existing != null) return existing;
        Connection fresh = new Connection(servers.get(id));
        connections.put(id, fresh);
        return fresh;
    }

    private int next(int id) { return serverIds.get((serverIds.indexOf(id) + 1) % serverIds.size()); }

    @Override
    public void close() {
        connections.values().forEach(Connection::close);
        connections.clear();
    }

    private static final class Connection {
        final Socket socket = new Socket();
        final DataOutputStream out;
        final DataInputStream in;

        Connection(InetSocketAddress address) throws IOException {
            try {
                socket.setTcpNoDelay(true);
                socket.connect(address, 500);
                out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            } catch (IOException error) {
                close();
                throw error;
            }
        }

        void send(ClientRequest request) throws IOException {
            Frames.write(out, ClientWire.encode(request));
            out.flush();
        }

        /** Next reply, or null after {@code timeoutMillis}. */
        ClientReply receive(int timeoutMillis) throws IOException {
            socket.setSoTimeout(timeoutMillis);
            try {
                return ClientWire.decodeReply(Frames.read(in));
            } catch (SocketTimeoutException timeout) {
                // The stream may now be mid-frame: drop this connection rather than resynchronize.
                throw new IOException("timed out", timeout);
            }
        }

        void close() {
            try { socket.close(); } catch (IOException ignored) { /* closing */ }
        }
    }

    private static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
