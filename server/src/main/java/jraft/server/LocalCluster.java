package jraft.server;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jraft.transport.ProxyTransport;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A real Raft group on localhost: N KvServer instances (real sockets, real files, real fsync, own
 * threads) with a {@link ProxyTransport} on EVERY directed link i -> j. Killing a node closes it
 * abruptly; restarting it recovers from its data directory. Used by the real-network chaos test
 * and the benchmarks; docker-compose runs the same KvServer as separate processes.
 */
public final class LocalCluster implements Closeable {
    private final List<Integer> ids;
    private final Path root;
    /** One registry per running process, like separate JVMs (a restarted node gets fresh meters). */
    private final Map<Integer, MeterRegistry> registries = new TreeMap<>();
    private final Map<Integer, Integer> raftPorts = new TreeMap<>();
    private final Map<Integer, Integer> clientPorts = new TreeMap<>();
    /** proxies.get(from).get(to) carries from's messages to to. */
    private final Map<Integer, Map<Integer, ProxyTransport>> proxies = new TreeMap<>();
    private final Map<Integer, KvServer> servers = new TreeMap<>();
    private final int snapshotThreshold;

    public LocalCluster(int size, Path root, long seed, int snapshotThreshold) throws IOException {
        this.root = root;
        this.snapshotThreshold = snapshotThreshold;
        this.ids = new ArrayList<>();
        for (int id = 1; id <= size; id++) ids.add(id);
        for (int id : ids) {
            raftPorts.put(id, freePort());
            clientPorts.put(id, freePort());
        }
        for (int from : ids) {
            Map<Integer, ProxyTransport> out = new TreeMap<>();
            for (int to : ids) {
                if (from == to) continue;
                out.put(to, new ProxyTransport(0, new InetSocketAddress("127.0.0.1", raftPorts.get(to)), seed * 100 + from * 10 + to));
            }
            proxies.put(from, out);
        }
        for (int id : ids) start(id);
    }

    public List<Integer> ids() { return ids; }

    public synchronized void start(int id) throws IOException {
        if (servers.containsKey(id)) return;
        Map<Integer, InetSocketAddress> peers = new TreeMap<>();
        for (Map.Entry<Integer, ProxyTransport> link : proxies.get(id).entrySet()) {
            peers.put(link.getKey(), new InetSocketAddress("127.0.0.1", link.getValue().port()));
        }
        KvServer.Settings base = KvServer.Settings.of(id, ids, peers, raftPorts.get(id), clientPorts.get(id),
                root.resolve("node-" + id));
        KvServer.Settings settings = new KvServer.Settings(base.id(), base.members(), base.raftPeers(), base.raftPort(),
                base.clientPort(), base.dataDir(), base.tickMillis(), base.electionTicks(), base.heartbeatTicks(),
                snapshotThreshold);
        IOException last = null;
        for (int attempt = 0; attempt < 50; attempt++) {   // the old process's port may linger briefly
            try {
                MeterRegistry registry = new SimpleMeterRegistry();
                servers.put(id, new KvServer(settings, registry));
                registries.put(id, registry);
                return;
            } catch (java.net.BindException busy) {
                last = busy;
                sleep(100);
            }
        }
        throw last;
    }

    /** kill -9 equivalent. */
    public synchronized void kill(int id) {
        KvServer server = servers.remove(id);
        if (server != null) server.close();
    }

    public synchronized MeterRegistry registry(int id) { return registries.get(id); }

    public synchronized boolean running(int id) { return servers.containsKey(id); }

    public synchronized Integer leader() {
        Integer best = null;
        long bestTerm = -1;
        for (KvServer server : servers.values()) {
            if (server.isLeader() && server.term() > bestTerm) {
                best = server.id();
                bestTerm = server.term();
            }
        }
        return best;
    }

    public Map<Integer, InetSocketAddress> clientAddresses() {
        Map<Integer, InetSocketAddress> addresses = new TreeMap<>();
        clientPorts.forEach((id, port) -> addresses.put(id, new InetSocketAddress("127.0.0.1", port)));
        return addresses;
    }

    public ProxyTransport link(int from, int to) { return proxies.get(from).get(to); }

    /** Cut {@code node} off from everyone (both directions). */
    public void isolate(int node, boolean on) {
        for (int other : ids) {
            if (other == node) continue;
            link(node, other).partition(on);
            link(other, node).partition(on);
        }
    }

    public void setLossyLinks(double dropProbability, int delayMillis) {
        proxies.values().forEach(out -> out.values().forEach(proxy -> {
            proxy.setDropProbability(dropProbability);
            proxy.setDelayMillis(delayMillis);
        }));
    }

    public void healAll() { proxies.values().forEach(out -> out.values().forEach(ProxyTransport::heal)); }

    /** Waits until some node is leader; returns its id or null after {@code timeoutMillis}. */
    public Integer awaitLeader(long timeoutMillis) {
        long until = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < until) {
            Integer leader = leader();
            if (leader != null) return leader;
            sleep(5);
        }
        return null;
    }

    @Override
    public synchronized void close() {
        servers.values().forEach(KvServer::close);
        servers.clear();
        proxies.values().forEach(out -> out.values().forEach(ProxyTransport::close));
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
