package jraft.server;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One KV server process (docker-compose / manual runs):
 * <pre>
 * java -cp ... jraft.server.ServerMain --id 1 --members 1,2,3 --raft-port 7001 --client-port 8001 \
 *      --metrics-port 9101 --data /data --peer 2=proxy:7012 --peer 3=proxy:7013
 * </pre>
 * {@code --peer} is where THIS node sends to; point it at a proxy to inject faults.
 */
public final class ServerMain {
    private ServerMain() { }

    public static void main(String[] args) throws Exception {
        int id = 0, raftPort = 7000, clientPort = 8000, metricsPort = 9100;
        List<Integer> members = new ArrayList<>();
        Map<Integer, InetSocketAddress> peers = new TreeMap<>();
        Path data = Path.of("data");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--id" -> id = Integer.parseInt(args[++i]);
                case "--members" -> { for (String m : args[++i].split(",")) members.add(Integer.parseInt(m.trim())); }
                case "--raft-port" -> raftPort = Integer.parseInt(args[++i]);
                case "--client-port" -> clientPort = Integer.parseInt(args[++i]);
                case "--metrics-port" -> metricsPort = Integer.parseInt(args[++i]);
                case "--data" -> data = Path.of(args[++i]);
                case "--peer" -> {
                    String[] peer = args[++i].split("=", 2);
                    peers.put(Integer.parseInt(peer[0]), address(peer[1]));
                }
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        if (id == 0 || members.isEmpty()) throw new IllegalArgumentException("--id and --members are required");
        MetricsEndpoint metrics = new MetricsEndpoint(metricsPort);
        KvServer server = new KvServer(KvServer.Settings.of(id, members, peers, raftPort, clientPort, data.resolve("node-" + id)),
                metrics.registry());
        System.out.println("node " + id + " up: raft :" + server.raftPort() + ", clients :" + server.clientPort()
                + ", metrics :" + metricsPort + "/metrics");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.close(); metrics.close(); }));
        Thread.currentThread().join();
    }

    static InetSocketAddress address(String hostPort) {
        int colon = hostPort.lastIndexOf(':');
        return new InetSocketAddress(hostPort.substring(0, colon), Integer.parseInt(hostPort.substring(colon + 1)));
    }
}
