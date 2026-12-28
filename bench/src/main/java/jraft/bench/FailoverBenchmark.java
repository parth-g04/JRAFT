package jraft.bench;

import jraft.server.KvClient;
import jraft.server.LocalCluster;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Leader fail-over time over real TCP: kill -9 the leader N times (default 50) while a client keeps
 * writing. Measured per kill:
 * <ul>
 *   <li>election: kill -> a new leader exists (any surviving node reports LEADER),</li>
 *   <li>unavailability: kill -> the first client write that completes after the kill.</li>
 * </ul>
 * Election timeouts are 180/210/240 ms (15 + 3*id ticks of 10 ms), heartbeats 30 ms.
 * Output: build/bench/failover.csv (one row per kill) and a p50/p99/max summary.
 * Args: [kills=50]
 */
public final class FailoverBenchmark {
    public static void main(String[] args) throws Exception {
        int kills = args.length > 0 ? Integer.parseInt(args[0]) : 50;
        Path out = Path.of("build", "bench", "failover.csv");
        Files.createDirectories(out.getParent());
        List<String> rows = new ArrayList<>(List.of("kill,old_leader,new_leader,election_ms,unavailable_ms"));
        long[] election = new long[kills];
        long[] unavailable = new long[kills];
        try (LocalCluster cluster = new LocalCluster(3, Files.createTempDirectory("jraft-failover-"), 11, 20_000)) {
            if (cluster.awaitLeader(10_000) == null) throw new IllegalStateException("no leader");
            AtomicLong lastWriteDone = new AtomicLong();
            Thread writer = new Thread(() -> {
                try (KvClient client = new KvClient(1, cluster.clientAddresses(), null, 100)) {
                    long n = 0;
                    while (!Thread.currentThread().isInterrupted()) {
                        client.put("k" + (n % 10), "v" + n++);
                        lastWriteDone.set(System.nanoTime());
                    }
                } catch (RuntimeException stopped) {
                    // interrupted at the end
                }
            }, "failover-writer");
            writer.setDaemon(true);
            writer.start();
            Thread.sleep(1_000);
            for (int k = 0; k < kills; k++) {
                Integer old = cluster.awaitLeader(10_000);
                if (old == null) throw new IllegalStateException("no leader before kill " + k);
                long killedAt = System.nanoTime();
                cluster.kill(old);
                Integer fresh = null;
                long electedAt = 0;
                while (fresh == null || fresh.equals(old)) {
                    fresh = cluster.leader();
                    electedAt = System.nanoTime();
                    if (fresh == null) Thread.sleep(1);
                    if (electedAt - killedAt > 30_000_000_000L) throw new IllegalStateException("no new leader");
                }
                while (lastWriteDone.get() < killedAt) Thread.sleep(1);
                election[k] = (electedAt - killedAt) / 1_000_000;
                unavailable[k] = (lastWriteDone.get() - killedAt) / 1_000_000;
                rows.add(k + "," + old + "," + fresh + "," + election[k] + "," + unavailable[k]);
                cluster.start(old);                // bring it back as a follower
                Thread.sleep(500);                 // let it catch up before the next kill
            }
            writer.interrupt();
        }
        Files.write(out, rows);
        System.out.println(summary("election", election));
        System.out.println(summary("unavailability", unavailable));
        System.out.println("wrote " + out.toAbsolutePath());
    }

    static String summary(String name, long[] millis) {
        long[] sorted = millis.clone();
        Arrays.sort(sorted);
        return String.format("%s over %d kills: p50 %d ms, p99 %d ms, max %d ms", name, sorted.length,
                sorted[(int) Math.ceil(0.5 * sorted.length) - 1], sorted[(int) Math.ceil(0.99 * sorted.length) - 1],
                sorted[sorted.length - 1]);
    }

    private FailoverBenchmark() { }
}
