package jraft.bench;

import jraft.server.KvClient;
import jraft.server.LocalCluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Real-TCP throughput benchmark (ARCHITECTURE.md section 8): ops/s and p50/p99 latency versus the
 * number of Raft groups (1, 2, 4; 3 nodes each, all on this machine) and the read ratio (50% and
 * 90% reads), 100-byte values. Keys are spread over the groups by hash(key) % 16 shards -> shard %
 * groups, i.e. a STATIC shard assignment: this measures how throughput scales when shards are
 * spread over more groups, without controller traffic or migrations (those are verified in
 * simulation). Writes are fsynced (persist before send), so the disk is usually the bottleneck.
 *
 * Output: CSV rows on stdout and in build/bench/throughput.csv.
 * Args: [secondsPerRun=10] [clientsPerGroup=8]
 */
public final class ClusterBenchmark {
    private static final int SHARDS = 16;
    private static final String VALUE = "x".repeat(100);

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 10;
        int clientsPerGroup = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        Path out = Path.of("build", "bench", "throughput.csv");
        Files.createDirectories(out.getParent());
        List<String> rows = new ArrayList<>(List.of("groups,read_ratio,clients,ops,seconds,ops_per_sec,p50_ms,p99_ms"));
        System.out.println(rows.getFirst());
        for (int groups : new int[]{1, 2, 4}) {
            for (double readRatio : new double[]{0.5, 0.9}) {
                String row = run(groups, readRatio, clientsPerGroup * groups, seconds);
                rows.add(row);
                System.out.println(row);
            }
        }
        Files.write(out, rows);
        System.out.println("wrote " + out.toAbsolutePath());
    }

    static String run(int groups, double readRatio, int clients, int seconds) throws Exception {
        List<LocalCluster> clusters = new ArrayList<>();
        try {
            for (int g = 0; g < groups; g++) {
                LocalCluster cluster = new LocalCluster(3, Files.createTempDirectory("jraft-bench-g" + g + "-"), 7 + g, 20_000);
                clusters.add(cluster);
            }
            for (LocalCluster cluster : clusters) {
                if (cluster.awaitLeader(10_000) == null) throw new IllegalStateException("no leader");
            }
            AtomicBoolean measuring = new AtomicBoolean(false);
            AtomicBoolean stop = new AtomicBoolean(false);
            List<long[]> latencies = new ArrayList<>();
            List<Thread> threads = new ArrayList<>();
            for (int c = 0; c < clients; c++) {
                long[] samples = new long[2_000_000];
                latencies.add(samples);
                int clientIndex = c;
                Thread thread = new Thread(() -> {
                    List<KvClient> perGroup = new ArrayList<>();
                    for (int g = 0; g < groups; g++) perGroup.add(new KvClient(10_000L * (g + 1) + clientIndex,
                            clusters.get(g).clientAddresses(), null, 1_000));
                    Random random = new Random(clientIndex);
                    int count = 0;
                    while (!stop.get()) {
                        String key = "key" + random.nextInt(1_000);
                        int shard = Math.floorMod(key.hashCode(), SHARDS);
                        KvClient client = perGroup.get(shard % groups);
                        long started = System.nanoTime();
                        if (random.nextDouble() < readRatio) client.get(key);
                        else client.put(key, VALUE);
                        long took = System.nanoTime() - started;
                        if (measuring.get() && count < samples.length - 1) samples[++count] = took;
                    }
                    samples[0] = count;
                    perGroup.forEach(KvClient::close);
                }, "bench-client-" + c);
                thread.start();
                threads.add(thread);
            }
            Thread.sleep(2_000);              // warm-up: JIT, connections, leader caches
            measuring.set(true);
            long started = System.nanoTime();
            Thread.sleep(seconds * 1000L);
            measuring.set(false);
            double elapsed = (System.nanoTime() - started) / 1e9;
            stop.set(true);
            for (Thread thread : threads) thread.join(30_000);
            int total = 0;
            for (long[] samples : latencies) total += (int) samples[0];
            long[] all = new long[total];
            int position = 0;
            for (long[] samples : latencies) {
                int n = (int) samples[0];
                System.arraycopy(samples, 1, all, position, n);
                position += n;
            }
            Arrays.sort(all);
            return String.format("%d,%.1f,%d,%d,%.1f,%.0f,%.2f,%.2f", groups, readRatio, clients, total, elapsed,
                    total / elapsed, percentile(all, 0.50) / 1e6, percentile(all, 0.99) / 1e6);
        } finally {
            clusters.forEach(LocalCluster::close);
        }
    }

    static long percentile(long[] sorted, double p) {
        if (sorted.length == 0) return 0;
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(p * sorted.length) - 1)];
    }

    private ClusterBenchmark() { }

    static Path tempDir(String prefix) throws IOException { return Files.createTempDirectory(prefix); }
}
