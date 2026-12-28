package jraft.sim;

import jraft.raftcore.Configuration;
import jraft.raftcore.NodeRole;
import jraft.raftcore.RaftCore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.TreeMap;

/**
 * Deterministic single-threaded scheduler for one three-node Raft group and its clients.
 * Every random choice comes from a Random seeded by the run's seed.
 */
public final class SimCluster {
    /** Anything that receives client replies and acts on ticks (a Clerk, or a scripted test client). */
    public interface Client {
        void onReply(ClientReply reply);
        default void tick(long now) { }
    }

    private record ClientEnvelope(long at, long order, int nodeId, ClientRequest request, ClientReply reply) { }

    /** Initial voters. */
    public static final List<Integer> NODE_IDS = List.of(1, 2, 3);
    /** Every server process; 4 and 5 start outside the cluster and can be added (Phase 6). */
    public static final List<Integer> ALL_NODE_IDS = List.of(1, 2, 3, 4, 5);
    private static final Configuration BOOTSTRAP = Configuration.ofVoters(NODE_IDS);
    private static final double CLIENT_DROP = 0.05;
    private static final double CLIENT_DUPLICATE = 0.05;
    private static final double STORM_DUPLICATE = 0.3;
    private static final int CLIENT_MAX_DELAY = 2;

    private final SimClock clock = new SimClock();
    private final SimNetwork network;
    private final Nemesis nemesis;
    private final Map<Integer, SimNode> nodes = new TreeMap<>();
    private final Map<Integer, SimDisk> disks = new TreeMap<>();
    private final Map<Long, Client> clients = new TreeMap<>();
    private final Random crashRandom;
    private final Random clientRandom;
    private final PriorityQueue<ClientEnvelope> clientQueue = new PriorityQueue<>(
            Comparator.comparingLong(ClientEnvelope::at).thenComparingLong(ClientEnvelope::order));
    private final boolean faults;
    /** Take a snapshot when this many entries sit in a node's in-memory log. */
    private final int snapshotThreshold;
    private final int snapshotChunkBytes;
    /** Small batches so catch-up takes many AppendEntries rounds. */
    private final int maxEntriesPerAppend = 8;
    private long clientOrder;
    private boolean duplicateStorm;
    private boolean unsafeLocalReads;
    private long eventTick = -1;
    private long eventCounter;
    private long snapshotsTaken;
    private long membershipChanges;
    private long leaderRemovals;
    private long snapshotsInstalled;
    private long crashPoints;
    /** Nodes that died at a crash point: id -> tick at which they restart. */
    private final Map<Integer, Long> pendingRestarts = new TreeMap<>();
    private HistoryRecorder historyRecorder;
    private long historySeed;

    /** Chaos cluster: random network faults, client-channel faults and a nemesis. Snapshots off. */
    public SimCluster(long seed) { this(seed, true, Integer.MAX_VALUE, RaftCore.DEFAULT_SNAPSHOT_CHUNK_BYTES); }

    /** Chaos cluster that snapshots every {@code snapshotThreshold} entries, sent in chunks of {@code chunkBytes}. */
    public static SimCluster chaos(long seed, int snapshotThreshold, int chunkBytes) {
        return new SimCluster(seed, true, snapshotThreshold, chunkBytes);
    }

    /** Fault-free cluster for scripted scenarios; faults are injected by the test itself. */
    public static SimCluster quiet(long seed) {
        return quiet(seed, Integer.MAX_VALUE, RaftCore.DEFAULT_SNAPSHOT_CHUNK_BYTES);
    }

    public static SimCluster quiet(long seed, int snapshotThreshold, int chunkBytes) {
        return new SimCluster(seed, false, snapshotThreshold, chunkBytes);
    }

    private SimCluster(long seed, boolean faults, int snapshotThreshold, int chunkBytes) {
        this.faults = faults;
        this.snapshotThreshold = snapshotThreshold;
        this.snapshotChunkBytes = chunkBytes;
        network = faults ? new SimNetwork(seed, 0.04, 0.01, 3) : new SimNetwork(seed, 0, 0, 1);
        nemesis = faults ? new Nemesis(seed ^ 0x5DEECE66DL) : null;
        crashRandom = new Random(seed * 31 + 7);
        clientRandom = new Random(seed * 17 + 3);
        historySeed = seed;
        for (int id : ALL_NODE_IDS) {
            SimDisk disk = new SimDisk();
            disks.put(id, disk);
            nodes.put(id, new SimNode(id, this, BOOTSTRAP, disk));
        }
    }

    public void tick() {
        long now = clock.advance();
        restartDueNodes(now);
        if (nemesis != null) nemesis.onTick(now, this);
        for (int id : List.copyOf(nodes.keySet())) guarded(id, SimNode::tick);
        for (SimNetwork.Delivery delivery : network.drainDue(now)) {
            guarded(delivery.to(), target -> target.receive(delivery.from(), delivery.message()));
        }
        while (!clientQueue.isEmpty() && clientQueue.peek().at() <= now) {
            ClientEnvelope envelope = clientQueue.remove();
            if (envelope.request() != null) {
                // A crashed node is absent: the request is lost and the client retries.
                guarded(envelope.nodeId(), target -> target.onClientRequest(envelope.request()));
            } else {
                Client client = clients.get(envelope.reply().clientId());
                if (client != null) client.onReply(envelope.reply());
            }
        }
        for (Client client : List.copyOf(clients.values())) client.tick(now);
    }

    public void runTicks(int ticks) { for (int i = 0; i < ticks; i++) tick(); }

    /**
     * Runs one call into a node. If its disk reaches an armed crash point, the process dies right
     * there, in the middle of executing its outputs: unsynced writes are lost (or torn) and the
     * node restarts from its disk a few ticks later.
     */
    private void guarded(int id, java.util.function.Consumer<SimNode> call) {
        SimNode node = nodes.get(id);
        if (node == null) return;
        try {
            call.accept(node);
        } catch (SimDisk.CrashPoint crash) {
            crashPoints++;
            crashNode(id);
            pendingRestarts.put(id, clock.now() + 3);
        }
    }

    private void restartDueNodes(long now) {
        var due = pendingRestarts.entrySet().iterator();
        while (due.hasNext()) {
            var restart = due.next();
            if (restart.getValue() > now) continue;
            due.remove();
            restartNode(restart.getKey());
        }
    }

    /** Arms {@code id}'s disk to crash at its {@code calls}-th storage call from now. */
    void armCrashPoint(int id, int calls) {
        if (nodes.containsKey(id)) disks.get(id).armCrash(calls);
    }

    /** Crashes that happened at an armed crash point (mid-output). */
    public long crashPoints() { return crashPoints; }

    // ---------------- client channel ----------------

    public void register(long clientId, Client client) { clients.put(clientId, client); }

    /** Client -> server. Partitions do not apply: a client can still reach an isolated old leader. */
    public void sendToServer(int nodeId, ClientRequest request) {
        enqueueClientMessage(nodeId, request, null);
    }

    void replyToClient(int fromNode, ClientReply reply) { enqueueClientMessage(fromNode, null, reply); }

    private void enqueueClientMessage(int nodeId, ClientRequest request, ClientReply reply) {
        if (faults && clientRandom.nextDouble() < CLIENT_DROP) return;
        int copies = 1;
        double duplicate = duplicateStorm ? STORM_DUPLICATE : CLIENT_DUPLICATE;
        if (faults && clientRandom.nextDouble() < duplicate) copies = 2;
        for (int copy = 0; copy < copies; copy++) {
            int delay = faults ? clientRandom.nextInt(CLIENT_MAX_DELAY + 1) : 0;
            clientQueue.add(new ClientEnvelope(clock.now() + delay + 1, clientOrder++, nodeId, request, reply));
        }
    }

    /**
     * Strictly increasing simulated time for history records: tick * 1000 + counter within the tick.
     * A finer clock than ticks keeps "A returned before B was called" exact for the checker.
     */
    public long eventTime() {
        if (eventTick != clock.now()) {
            eventTick = clock.now();
            eventCounter = 0;
        }
        return clock.now() * 1000 + ++eventCounter;
    }

    // ---------------- admin API (membership) ----------------

    /** Asks the current leader to add {@code server} (as a learner; promoted when caught up). */
    public RaftCore.ConfigChangeStatus addServer(int server) {
        SimNode leader = leader();
        if (leader == null) return RaftCore.ConfigChangeStatus.NOT_LEADER;
        RaftCore.ConfigChangeStatus[] status = { RaftCore.ConfigChangeStatus.NOT_LEADER };
        guarded(leader.core().id(), node -> status[0] = node.addServer(server));
        if (status[0] == RaftCore.ConfigChangeStatus.ACCEPTED) membershipChanges++;
        return status[0];
    }

    public RaftCore.ConfigChangeStatus removeServer(int server) {
        SimNode leader = leader();
        if (leader == null) return RaftCore.ConfigChangeStatus.NOT_LEADER;
        RaftCore.ConfigChangeStatus[] result = { RaftCore.ConfigChangeStatus.NOT_LEADER };
        guarded(leader.core().id(), node -> result[0] = node.removeServer(server));
        RaftCore.ConfigChangeStatus status = result[0];
        if (status == RaftCore.ConfigChangeStatus.ACCEPTED) {
            membershipChanges++;
            if (server == leader.core().id()) leaderRemovals++;
        }
        return status;
    }

    /** The leader's current configuration, or null without a leader. */
    public Configuration configuration() {
        SimNode leader = leader();
        return leader == null ? null : leader.core().configuration();
    }

    /** Accepted addServer/removeServer requests (automatic learner promotions not included). */
    public long membershipChanges() { return membershipChanges; }
    public long leaderRemovals() { return leaderRemovals; }

    // ---------------- faults ----------------

    void setDuplicateStorm(boolean on) {
        duplicateStorm = on;
        network.configure(0.04, on ? STORM_DUPLICATE : 0.01, 3);
    }

    public void crashNode(int id) {
        SimNode removed = nodes.remove(id);
        if (removed == null) return;
        disks.get(id).crash(crashRandom);
        network.crash(id);
    }

    public void restartNode(int id) {
        if (nodes.containsKey(id)) return;
        network.restart(id);
        nodes.put(id, new SimNode(id, this, BOOTSTRAP, disks.get(id)));
    }

    public void healNetwork() { if (nemesis != null) nemesis.heal(network); else network.heal(); }

    public void finishFaults() {
        if (nemesis != null) nemesis.finish(this);
        disks.values().forEach(SimDisk::disarm);
        pendingRestarts.clear();
        if (duplicateStorm) setDuplicateStorm(false);
        for (int id : ALL_NODE_IDS) restartNode(id);
        network.heal();
    }

    void countSnapshotTaken() { snapshotsTaken++; }
    void countSnapshotInstalled() { snapshotsInstalled++; }
    public long snapshotsTaken() { return snapshotsTaken; }
    public long snapshotsInstalled() { return snapshotsInstalled; }
    int snapshotThreshold() { return snapshotThreshold; }
    int snapshotChunkBytes() { return snapshotChunkBytes; }
    int maxEntriesPerAppend() { return maxEntriesPerAppend; }
    public SimDisk disk(int id) { return disks.get(id); }

    /** Test-only negative control: serve GETs from local state without ReadIndex. */
    public void setUnsafeLocalReads(boolean unsafe) { unsafeLocalReads = unsafe; }
    boolean unsafeLocalReads() { return unsafeLocalReads; }

    // ---------------- inspection ----------------

    public SimNode leader() {
        return nodes.values().stream().filter(node -> node.core().role() == NodeRole.LEADER).findFirst().orElse(null);
    }

    public Integer leaderId() {
        SimNode leader = leader();
        return leader == null ? null : leader.core().id();
    }

    /** Leader among the given nodes (e.g. one side of a partition). */
    public Integer leaderAmong(List<Integer> ids) {
        for (int id : ids) {
            SimNode node = nodes.get(id);
            if (node != null && node.core().role() == NodeRole.LEADER) return id;
        }
        return null;
    }

    public void setHistorySeed(long seed) {
        historySeed = seed;
        historyRecorder = new HistoryRecorder(java.nio.file.Path.of("build", "histories", seed + ".jsonl"));
    }

    public HistoryRecorder history() { return historyRecorder; }
    public long seed() { return historySeed; }
    public SimClock clock() { return clock; }
    public SimNetwork network() { return network; }
    SimNode node(int id) { return nodes.get(id); }
    public String describeNodes() { return nodes.values().stream().map(SimNode::describe).toList().toString(); }

    /** State machines of the members (voters and learners) of the leader's configuration. */
    public List<KvStateMachine> memberStateMachines() {
        Configuration configuration = configuration();
        List<KvStateMachine> machines = new ArrayList<>();
        if (configuration == null) return machines;
        for (int member : configuration.members()) {
            SimNode node = nodes.get(member);
            if (node != null) machines.add(node.stateMachine());
        }
        return machines;
    }

    public List<KvStateMachine> stateMachines() {
        List<KvStateMachine> machines = new ArrayList<>();
        nodes.values().forEach(node -> machines.add(node.stateMachine()));
        return List.copyOf(machines);
    }
}
