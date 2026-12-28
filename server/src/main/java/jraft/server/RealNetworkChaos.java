package jraft.server;

import jraft.sim.HistoryRecorder;
import jraft.sim.LinearizabilityChecker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Real-network chaos (Phase 8): a 3-node group over real TCP, real files and real fsync, with a
 * ProxyTransport on every link. Clients run random GET/PUT/APPEND on a few keys while a chaos
 * thread, driven by a seeded Random, partitions nodes (often the leader), makes links lossy and
 * slow, and kill -9s / restarts nodes. Afterwards everything is healed, every operation completes,
 * and the wall-clock history is checked for linearizability (build/histories/real-SEED.jsonl, also
 * readable by tools/porcupine-check).
 *
 * Unlike the simulator, thread scheduling and timing are real, so a seed fixes the fault plan but
 * not the exact interleaving: a failure is reproduced by re-running the seed (often), and studied
 * through its history file.
 */
public final class RealNetworkChaos {
    public record Outcome(long seed, int operations, int faults, int kills, Path history) { }

    private RealNetworkChaos() { }

    public static void main(String[] args) throws Exception {
        long seed = 1;
        int seconds = 20;
        int runs = 1;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--seed" -> seed = Long.parseLong(args[++i]);
                case "--seconds" -> seconds = Integer.parseInt(args[++i]);
                case "--runs" -> runs = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        for (int run = 0; run < runs; run++) {
            Outcome outcome = run(seed + run, seconds * 1000L, 3, 4);
            System.out.println("real-network chaos seed " + outcome.seed() + ": linearizable, " + outcome.operations()
                    + " operations, " + outcome.faults() + " faults (" + outcome.kills() + " kill -9), history "
                    + outcome.history());
        }
    }

    public static Outcome run(long seed, long faultMillis, int clients, int keys) throws Exception {
        Path data = Files.createTempDirectory("jraft-real-" + seed + "-");
        Path historyPath = Path.of("build", "histories", "real-" + seed + ".jsonl");
        HistoryRecorder history = new HistoryRecorder(historyPath);
        AtomicBoolean faultsOn = new AtomicBoolean(true);
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicInteger operations = new AtomicInteger();
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        int faults = 0;
        int kills = 0;
        try (LocalCluster cluster = new LocalCluster(3, data, seed, 200)) {
            if (cluster.awaitLeader(10_000) == null) throw new IllegalStateException("no initial leader");
            List<Thread> workers = new ArrayList<>();
            for (int c = 1; c <= clients; c++) {
                long clientId = c;
                Thread worker = new Thread(() -> {
                    Random random = new Random(seed * 1_000 + clientId);
                    try (KvClient client = new KvClient(clientId, cluster.clientAddresses(), history, 300)) {
                        long sequence = 0;
                        while (!stop.get()) {
                            String key = "k" + random.nextInt(keys);
                            String value = "c" + clientId + "s" + (++sequence) + ";";
                            double choice = random.nextDouble();
                            if (choice < 0.4) client.get(key);
                            else if (choice < 0.7) client.put(key, value);
                            else client.append(key, value);
                            operations.incrementAndGet();
                        }
                    } catch (Throwable failure) {
                        errors.add(failure);
                    }
                }, "chaos-client-" + c);
                worker.start();
                workers.add(worker);
            }

            Random nemesis = new Random(seed ^ 0x5DEECE66DL);
            long end = System.currentTimeMillis() + faultMillis;
            Integer killed = null;
            Integer isolated = null;
            while (System.currentTimeMillis() < end) {
                LocalCluster.sleep(150 + nemesis.nextInt(350));
                faults++;
                int action = nemesis.nextInt(4);
                if (action == 0 && isolated == null) {
                    Integer leader = cluster.leader();
                    isolated = leader != null && nemesis.nextBoolean() ? leader : 1 + nemesis.nextInt(3);
                    cluster.isolate(isolated, true);
                } else if (action == 1 && killed == null) {
                    Integer leader = cluster.leader();
                    killed = leader != null && nemesis.nextBoolean() ? leader : 1 + nemesis.nextInt(3);
                    cluster.kill(killed);
                    kills++;
                } else if (action == 2) {
                    cluster.setLossyLinks(nemesis.nextDouble() * 0.2, nemesis.nextInt(15));
                } else {
                    if (isolated != null) cluster.isolate(isolated, false);
                    if (killed != null) cluster.start(killed);
                    cluster.healAll();
                    isolated = null;
                    killed = null;
                }
            }
            faultsOn.set(false);
            cluster.healAll();
            if (killed != null) cluster.start(killed);
            if (cluster.awaitLeader(20_000) == null) throw new IllegalStateException("no leader after healing");
            LocalCluster.sleep(1_000);       // let in-flight operations finish on the healed cluster
            stop.set(true);
            for (Thread worker : workers) worker.join(130_000);
        }
        if (!errors.isEmpty()) {
            throw new IllegalStateException("real-network seed " + seed + ": client failed: " + errors.getFirst(), errors.getFirst());
        }
        LinearizabilityChecker.Result result = LinearizabilityChecker.check(history.operations());
        if (!result.linearizable()) {
            throw new IllegalStateException("real-network seed " + seed + " is NOT linearizable for key " + result.key()
                    + "; history " + historyPath.toAbsolutePath() + ". Reproduce: make real-chaos SEED=" + seed);
        }
        return new Outcome(seed, operations.get(), faults, kills, historyPath);
    }
}
