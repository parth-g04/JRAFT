package jraft.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A real 3-node group on localhost: TCP, files, fsync, threads. */
class KvServerTest {
    @TempDir Path data;

    @Test
    void electsALeaderAndServesLinearizableReadsAndWrites() throws Exception {
        try (LocalCluster cluster = new LocalCluster(3, data, 1, 1_000);
             KvClient client = new KvClient(1, cluster.clientAddresses(), null, 500)) {
            assertThat(cluster.awaitLeader(10_000)).isNotNull();
            client.put("a", "1");
            client.append("a", "2");
            assertThat(client.get("a").value()).isEqualTo("12");
            assertThat(client.get("missing").found()).isFalse();
        }
    }

    @Test
    void committedDataSurvivesKillingTheLeaderAndRestartingEveryNode() throws Exception {
        try (LocalCluster cluster = new LocalCluster(3, data, 2, 50)) {   // small threshold: snapshots too
            try (KvClient client = new KvClient(1, cluster.clientAddresses(), null, 500)) {
                for (int i = 0; i < 120; i++) client.append("log", i + ",");
                int leader = cluster.awaitLeader(10_000);
                cluster.kill(leader);
                client.append("log", "after-kill,");
                for (int id : cluster.ids()) cluster.kill(id);
                for (int id : cluster.ids()) cluster.start(id);
            }
            try (KvClient client = new KvClient(2, cluster.clientAddresses(), null, 500)) {
                String value = client.get("log").value();
                assertThat(value).startsWith("0,1,2,");
                assertThat(value).contains("119,after-kill,");
            }
        }
    }

    @Test
    void anIsolatedOldLeaderCannotServeReads() throws Exception {
        try (LocalCluster cluster = new LocalCluster(3, data, 3, 1_000);
             KvClient writer = new KvClient(1, cluster.clientAddresses(), null, 300)) {
            writer.put("x", "old");
            int oldLeader = cluster.awaitLeader(10_000);
            cluster.isolate(oldLeader, true);
            writer.put("x", "new");           // the majority elects a new leader and commits
            // A client talking ONLY to the isolated old leader must never see "old" as current:
            // ReadIndex needs a heartbeat quorum, so the read fails (WRONG_LEADER) until healed.
            try (KvClient stale = new KvClient(2, java.util.Map.of(oldLeader, cluster.clientAddresses().get(oldLeader)), null, 300)) {
                Thread reader = new Thread(() -> stale.get("x"));
                reader.setDaemon(true);
                reader.start();
                reader.join(1_500);
                assertThat(reader.isAlive()).as("stale read must not complete while partitioned").isTrue();
                cluster.isolate(oldLeader, false);
            }
            assertThat(writer.get("x").value()).isEqualTo("new");
        }
    }
}
