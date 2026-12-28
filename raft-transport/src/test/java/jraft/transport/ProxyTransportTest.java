package jraft.transport;

import static org.assertj.core.api.Assertions.assertThat;

import jraft.raftcore.Message;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ProxyTransportTest {
    @Test
    void forwardsPartitionsAndHeals() throws Exception {
        int port2 = TcpTransportTest.freePort();
        BlockingQueue<Message> at2 = new LinkedBlockingQueue<>();
        try (TcpTransport two = new TcpTransport(2, port2, Map.of(), (from, m) -> at2.add(m));
             ProxyTransport proxy = new ProxyTransport(0, new InetSocketAddress("127.0.0.1", port2), 1);
             TcpTransport one = new TcpTransport(1, 0, Map.of(2, new InetSocketAddress("127.0.0.1", proxy.port())), (f, m) -> { })) {
            one.send(2, new Message.VoteReply(1, true));
            assertThat(at2.poll(5, TimeUnit.SECONDS)).isEqualTo(new Message.VoteReply(1, true));

            proxy.partition(true);
            for (int i = 0; i < 20; i++) { one.send(2, new Message.VoteReply(2, true)); Thread.sleep(10); }
            assertThat(at2.poll(500, TimeUnit.MILLISECONDS)).isNull();

            proxy.heal();
            Message delivered = null;
            for (int attempt = 0; attempt < 50 && delivered == null; attempt++) {
                one.send(2, new Message.VoteReply(3, true));
                delivered = at2.poll(200, TimeUnit.MILLISECONDS);
            }
            assertThat(delivered).isEqualTo(new Message.VoteReply(3, true));
        }
    }

    @Test
    void dropProbabilityOneDropsEveryFrameButKeepsTheConnection() throws Exception {
        int port2 = TcpTransportTest.freePort();
        BlockingQueue<Message> at2 = new LinkedBlockingQueue<>();
        try (TcpTransport two = new TcpTransport(2, port2, Map.of(), (from, m) -> at2.add(m));
             ProxyTransport proxy = new ProxyTransport(0, new InetSocketAddress("127.0.0.1", port2), 1);
             TcpTransport one = new TcpTransport(1, 0, Map.of(2, new InetSocketAddress("127.0.0.1", proxy.port())), (f, m) -> { })) {
            proxy.setDropProbability(1.0);
            for (int i = 0; i < 20; i++) one.send(2, new Message.VoteReply(1, true));
            assertThat(at2.poll(500, TimeUnit.MILLISECONDS)).isNull();
            proxy.setDropProbability(0);
            one.send(2, new Message.VoteReply(9, false));
            assertThat(at2.poll(5, TimeUnit.SECONDS)).isEqualTo(new Message.VoteReply(9, false));
        }
    }
}
