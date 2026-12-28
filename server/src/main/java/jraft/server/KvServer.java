package jraft.server;

import io.micrometer.core.instrument.MeterRegistry;
import jraft.raftcore.Configuration;
import jraft.raftcore.LogEntry;
import jraft.raftcore.Message;
import jraft.raftcore.NodeRole;
import jraft.raftcore.Output;
import jraft.raftcore.RaftCore;
import jraft.raftcore.Snapshot;
import jraft.sim.ClientReply;
import jraft.sim.ClientRequest;
import jraft.sim.KvCommand;
import jraft.sim.KvCommandCodec;
import jraft.sim.KvStateMachine;
import jraft.storage.FileStorage;
import jraft.storage.HardState;
import jraft.transport.Frames;
import jraft.transport.StorageOutputHandler;
import jraft.transport.TcpTransport;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One real KV server process: RaftCore + FileStorage (WAL, fsync) + TcpTransport + KvStateMachine,
 * plus a TCP listener for clients. It is the real-I/O twin of the simulator's SimNode: the
 * output-handling logic is the same, line for line where possible.
 *
 * Threading: ONE event-loop thread owns RaftCore, the storage and the state machine. Network
 * reader threads and the ticker only enqueue work onto that loop, so RaftCore stays
 * single-threaded exactly as in the simulator. Persist-before-send holds because outputs are
 * executed in order and every Send/Apply flushes the WAL first (StorageOutputHandler).
 */
public final class KvServer implements Closeable {
    /** Static description of one node. {@code raftPeers} are where this node SENDS to (may be proxies). */
    public record Settings(int id, List<Integer> members, Map<Integer, InetSocketAddress> raftPeers,
                           int raftPort, int clientPort, Path dataDir, int tickMillis, int electionTicks,
                           int heartbeatTicks, int snapshotThreshold) {
        /** Defaults: 10 ms ticks; election timeout 150 ms + 30 ms per node id (deterministic stagger). */
        public static Settings of(int id, List<Integer> members, Map<Integer, InetSocketAddress> raftPeers,
                                  int raftPort, int clientPort, Path dataDir) {
            return new Settings(id, members, raftPeers, raftPort, clientPort, dataDir, 10, 15 + id * 3, 3, 5_000);
        }
    }

    private record Pending(ClientRequest request, ClientConnection connection, long arrivedNanos) { }

    private final Settings settings;
    private final ExecutorService loop;
    private final ScheduledExecutorService ticker;
    private final FileStorage storage;
    private final StorageOutputHandler persistence;
    private final RaftCore core;
    private final KvStateMachine stateMachine = new KvStateMachine();
    private final TcpTransport transport;
    private final ServerSocket clientServer;
    private final NodeMetrics metrics;
    private final Map<Long, Pending> pendingWrites = new TreeMap<>();
    private final Map<Long, Pending> pendingReads = new TreeMap<>();
    private final Set<ClientConnection> connections = ConcurrentHashMap.newKeySet();
    private long nextReadId;
    private boolean executing;
    private NodeRole lastRole = NodeRole.FOLLOWER;
    private volatile boolean closed;
    private volatile Integer leaderHint;

    public KvServer(Settings settings, MeterRegistry registry) throws IOException {
        this.settings = settings;
        this.metrics = new NodeMetrics(registry, settings.id());
        this.storage = new FileStorage(settings.dataDir(), FileStorage.DEFAULT_SEGMENT_BYTES, registry);
        // Recovery (same as SimNode): latest snapshot, then committed WAL entries after it.
        HardState hardState = storage.loadHardState();
        Snapshot snapshot = storage.loadSnapshot();
        List<LogEntry> recovered = RaftCore.entriesAfter(snapshot, storage.loadLog());
        this.core = new RaftCore(settings.id(), Configuration.ofVoters(settings.members()), settings.electionTicks(),
                settings.heartbeatTicks(), hardState.currentTerm(), hardState.votedFor(), hardState.commitIndex(),
                snapshot, recovered);
        stateMachine.restore(snapshot.data());
        for (LogEntry entry : recovered) {
            if (entry.index() > core.commitIndex()) break;
            stateMachine.apply(entry);
        }
        this.persistence = new StorageOutputHandler(storage, entries -> { }, data -> { });
        this.loop = Executors.newSingleThreadExecutor(runnable -> daemon(runnable, "kv-loop-" + settings.id()));
        this.transport = new TcpTransport(settings.id(), settings.raftPort(), settings.raftPeers(),
                (from, message) -> submit(() -> execute(core.step(from, message))));
        this.clientServer = new ServerSocket();
        clientServer.setReuseAddress(true);
        clientServer.bind(new InetSocketAddress(settings.clientPort()));
        daemon(this::acceptClients, "kv-clients-" + settings.id()).start();
        this.ticker = Executors.newSingleThreadScheduledExecutor(runnable -> daemon(runnable, "kv-tick-" + settings.id()));
        ticker.scheduleAtFixedRate(() -> submit(() -> execute(core.tick())), settings.tickMillis(),
                settings.tickMillis(), TimeUnit.MILLISECONDS);
        publish();
    }

    public int id() { return settings.id(); }
    public int raftPort() { return transport.port(); }
    public int clientPort() { return clientServer.getLocalPort(); }
    public boolean isLeader() { return metrics.leader; }
    public long term() { return metrics.term; }
    public long commitIndex() { return metrics.commitIndex; }

    /** Runs {@code work} on the event loop; dropped once the server is closed (like a dead process). */
    private void submit(Runnable work) {
        if (closed) return;
        try {
            loop.execute(() -> {
                if (closed) return;
                try {
                    work.run();
                } catch (RuntimeException fatal) {
                    if (closed) return;   // killed mid-fsync: the interrupt closed the file channel
                    // A storage failure must stop the node: continuing could violate persist-before-send.
                    System.err.println("node " + settings.id() + " stopping after fatal error: " + fatal);
                    close();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            // closed concurrently
        }
    }

    // ---------------- client requests (same rules as SimNode.onClientRequest) ----------------

    private void onClientRequest(ClientConnection connection, ClientRequest request) {
        Pending pending = new Pending(request, connection, System.nanoTime());
        if (core.role() != NodeRole.LEADER) {
            reply(pending, ClientReply.Status.WRONG_LEADER, null);
            return;
        }
        if (request.operation() == KvCommand.Operation.GET) {   // linearizable read via ReadIndex
            long readId = ++nextReadId;
            pendingReads.put(readId, pending);
            execute(core.readIndex(readId));
            return;
        }
        KvStateMachine.Result cached = stateMachine.cachedResult(request.clientId(), request.sequence());
        if (cached != null) {   // retry of an applied write: cached reply, no second apply
            reply(pending, ClientReply.Status.OK, cached.value());
            return;
        }
        if (stateMachine.alreadyApplied(request.clientId(), request.sequence())) return;   // client moved on
        List<Output> outputs = core.propose(KvCommandCodec.encode(request.toCommand()));
        for (Output output : outputs) {
            if (output instanceof Output.AppendToLog append) pendingWrites.put(append.entries().getLast().index(), pending);
        }
        execute(outputs);
    }

    // ---------------- output execution (persist before send) ----------------

    private void execute(List<Output> outputs) {
        boolean outermost = !executing;
        executing = true;
        try {
            executeOutputs(outputs);
            if (outermost && core.logSize() >= settings.snapshotThreshold() && core.lastApplied() > core.snapshot().index()) {
                executeOutputs(core.compact(core.lastApplied(), stateMachine.snapshot()));
            }
        } finally {
            if (outermost) executing = false;
        }
        if (outermost) publish();
    }

    private void executeOutputs(List<Output> outputs) {
        for (Output output : outputs) {
            switch (output) {
                case Output.PersistHardState state ->   // flushes the WAL, then writes hardstate.bin
                        persistence.persistHardState(state.term(), state.votedFor(), state.commitIndex());
                case Output.AppendToLog append -> persistence.appendToLog(append.entries());
                case Output.TruncateLog truncate -> persistence.truncateLog(truncate.fromIndex());
                case Output.ApplyEntries apply -> {
                    persistence.flush();
                    for (LogEntry entry : apply.entries()) {
                        stateMachine.apply(entry);
                        answerWrite(entry);
                    }
                }
                case Output.Send send -> {
                    persistence.flush();   // never reply/vote/ack before the state it depends on is durable
                    transport.send(send.peerId(), send.message());
                }
                case Output.ReadReady ready -> {
                    Pending pending = pendingReads.remove(ready.readId());
                    if (pending != null) replyWithRead(pending);
                }
                case Output.ReadFailed failed -> {
                    Pending pending = pendingReads.remove(failed.readId());
                    if (pending != null) reply(pending, ClientReply.Status.WRONG_LEADER, null);
                }
                case Output.SaveSnapshot save -> {
                    persistence.flush();
                    persistence.saveSnapshot(save.snapshot());
                }
                case Output.ApplySnapshot install -> {
                    persistence.flush();
                    persistence.saveSnapshot(install.snapshot());
                    stateMachine.restore(install.snapshot().data());
                    answerWritesCoveredBy(install.snapshot().index());
                }
            }
        }
    }

    private void answerWrite(LogEntry entry) {
        Pending pending = pendingWrites.remove(entry.index());
        if (pending == null) return;
        KvCommand applied = entry.isConfig() || entry.command().length == 0 ? null : KvCommandCodec.decode(entry.command());
        ClientRequest request = pending.request();
        if (applied == null || applied.clientId() != request.clientId() || applied.sequence() != request.sequence()) {
            reply(pending, ClientReply.Status.WRONG_LEADER, null);   // another leader's entry won this index
            return;
        }
        KvStateMachine.Result result = stateMachine.cachedResult(request.clientId(), request.sequence());
        if (result != null) reply(pending, ClientReply.Status.OK, result.value());
    }

    private void answerWritesCoveredBy(long snapshotIndex) {
        var iterator = pendingWrites.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.getKey() > snapshotIndex) break;
            iterator.remove();
            ClientRequest request = entry.getValue().request();
            KvStateMachine.Result result = stateMachine.cachedResult(request.clientId(), request.sequence());
            if (result != null) reply(entry.getValue(), ClientReply.Status.OK, result.value());
            else reply(entry.getValue(), ClientReply.Status.WRONG_LEADER, null);
        }
    }

    private void replyWithRead(Pending pending) {
        KvStateMachine.Result result = stateMachine.read(pending.request().key());
        reply(pending, result.found() ? ClientReply.Status.OK : ClientReply.Status.NO_KEY, result.value());
    }

    private void reply(Pending pending, ClientReply.Status status, String value) {
        ClientRequest request = pending.request();
        pending.connection().send(new ClientReply(request.clientId(), request.sequence(), status, value, core.leaderId()));
        metrics.operation(request.operation().name().toLowerCase(), status.name(), System.nanoTime() - pending.arrivedNanos());
    }

    /** Copy a few numbers for metrics/tests (read from other threads). */
    private void publish() {
        NodeRole role = core.role();
        if (role == NodeRole.CANDIDATE && lastRole != NodeRole.CANDIDATE) metrics.electionStarted();
        lastRole = role;
        metrics.term = core.currentTerm();
        metrics.commitIndex = core.commitIndex();
        metrics.lastApplied = core.lastApplied();
        metrics.leader = role == NodeRole.LEADER;
        leaderHint = core.leaderId();
    }

    // ---------------- client connections ----------------

    private void acceptClients() {
        while (!closed) {
            try {
                Socket socket = clientServer.accept();
                socket.setTcpNoDelay(true);
                ClientConnection connection = new ClientConnection(socket);
                connections.add(connection);
                daemon(connection::readLoop, "kv-client-" + settings.id()).start();
            } catch (IOException error) {
                if (!closed) sleepQuietly(20);
            }
        }
    }

    private final class ClientConnection {
        private final Socket socket;
        private final DataOutputStream out;

        ClientConnection(Socket socket) throws IOException {
            this.socket = socket;
            this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        }

        void readLoop() {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()))) {
                while (!closed) {
                    ClientRequest request = ClientWire.decodeRequest(Frames.read(in));
                    submit(() -> onClientRequest(this, request));
                }
            } catch (IOException | IllegalArgumentException ended) {
                // client went away or sent garbage
            } finally {
                close();
            }
        }

        synchronized void send(ClientReply reply) {
            try {
                Frames.write(out, ClientWire.encode(reply));
                out.flush();
            } catch (IOException gone) {
                close();   // the client will time out and retry with the same sequence number
            }
        }

        void close() {
            connections.remove(this);
            try { socket.close(); } catch (IOException ignored) { /* closing */ }
        }
    }

    // ---------------- lifecycle ----------------

    /**
     * Stops the process abruptly, like {@code kill -9}: no goodbye messages, nothing flushed that
     * the protocol did not already flush. What persist-before-send made durable is all that survives.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        ticker.shutdownNow();
        loop.shutdownNow();
        transport.close();
        try { clientServer.close(); } catch (IOException ignored) { /* closing */ }
        connections.forEach(ClientConnection::close);
        try {
            loop.awaitTermination(2, TimeUnit.SECONDS);
            storage.closeWithoutFlush();
        } catch (InterruptedException | IOException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void sleepQuietly(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
