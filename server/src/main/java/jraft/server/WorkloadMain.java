package jraft.server;

import jraft.sim.HistoryRecorder;
import jraft.sim.LinearizabilityChecker;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Client workload against a running (multi-process) cluster, e.g. docker-compose while
 * scripts/chaos.sh breaks links and kills containers. Records a wall-clock history and checks it.
 * <pre>
 * java -cp ... jraft.server.WorkloadMain --server 1=localhost:8001 --server 2=localhost:8002 \
 *      --server 3=localhost:8003 --clients 3 --seconds 60 --history build/histories/docker.jsonl
 * </pre>
 */
public final class WorkloadMain {
    private WorkloadMain() { }

    public static void main(String[] args) throws Exception {
        Map<Integer, InetSocketAddress> servers = new TreeMap<>();
        int clients = 3, seconds = 30;
        Path historyPath = Path.of("build", "histories", "workload.jsonl");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--server" -> {
                    String[] spec = args[++i].split("=", 2);
                    servers.put(Integer.parseInt(spec[0]), ServerMain.address(spec[1]));
                }
                case "--clients" -> clients = Integer.parseInt(args[++i]);
                case "--seconds" -> seconds = Integer.parseInt(args[++i]);
                case "--history" -> historyPath = Path.of(args[++i]);
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        HistoryRecorder history = new HistoryRecorder(historyPath);
        long end = System.currentTimeMillis() + seconds * 1000L;
        List<Thread> workers = new ArrayList<>();
        for (int c = 1; c <= clients; c++) {
            long clientId = c;
            Thread worker = new Thread(() -> {
                Random random = new Random(clientId);
                try (KvClient client = new KvClient(clientId, servers, history, 500)) {
                    long sequence = 0;
                    while (System.currentTimeMillis() < end) {
                        String key = "k" + random.nextInt(5);
                        double choice = random.nextDouble();
                        if (choice < 0.4) client.get(key);
                        else if (choice < 0.7) client.put(key, "c" + clientId + "s" + (++sequence) + ";");
                        else client.append(key, "c" + clientId + "s" + (++sequence) + ";");
                    }
                }
            });
            worker.start();
            workers.add(worker);
        }
        for (Thread worker : workers) worker.join();
        LinearizabilityChecker.Result result = LinearizabilityChecker.check(history.operations());
        System.out.println(history.operations().size() + " operations; " + (result.linearizable()
                ? "linearizable (Java checker). Cross-check: make check-history FILE=" + historyPath
                : "NOT linearizable for key " + result.key()));
        System.exit(result.linearizable() ? 0 : 1);
    }
}
