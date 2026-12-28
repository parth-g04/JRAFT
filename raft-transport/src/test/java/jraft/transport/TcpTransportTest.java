package jraft.transport;

import static org.assertj.core.api.Assertions.assertThat;

import jraft.raftcore.Message;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TcpTransportTest {
    record Received(int from, Message message) { }

    static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }

    static Message poll(BlockingQueue<Received> queue) throws InterruptedException {
        Received received = queue.poll(5, TimeUnit.SECONDS);
        return received == null ? null : received.message();
    }

    @Test
    void deliversMessagesBothWaysWithSenderId() throws Exception {
        int port1 = freePort(), port2 = freePort();
        BlockingQueue<Received> at1 = new LinkedBlockingQueue<>(), at2 = new LinkedBlockingQueue<>();
        try (TcpTransport one = new TcpTransport(1, port1, Map.of(2, new InetSocketAddress("127.0.0.1", port2)),
                     (from, m) -> at1.add(new Received(from, m)));
             TcpTransport two = new TcpTransport(2, port2, Map.of(1, new InetSocketAddress("127.0.0.1", port1)),
                     (from, m) -> at2.add(new Received(from, m)))) {
            one.send(2, new Message.VoteRequest(1, 1, 0, 0));
            Received received = at2.poll(5, TimeUnit.SECONDS);
            assertThat(received).isEqualTo(new Received(1, new Message.VoteRequest(1, 1, 0, 0)));
            two.send(1, new Message.VoteReply(1, true));
            assertThat(poll(at1)).isEqualTo(new Message.VoteReply(1, true));
        }
    }

    @Test
    void reconnectsAfterThePeerRestarts() throws Exception {
        int port1 = freePort(), port2 = freePort();
        BlockingQueue<Received> at2 = new LinkedBlockingQueue<>();
        try (TcpTransport one = new TcpTransport(1, port1, Map.of(2, new InetSocketAddress("127.0.0.1", port2)), (f, m) -> { })) {
            TcpTransport two = new TcpTransport(2, port2, Map.of(), (from, m) -> at2.add(new Received(from, m)));
            one.send(2, new Message.VoteReply(1, true));
            assertThat(poll(at2)).isNotNull();
            two.close();
            Thread.sleep(200);
            try (TcpTransport again = new TcpTransport(2, port2, Map.of(), (from, m) -> at2.add(new Received(from, m)))) {
                Message delivered = null;
                for (int attempt = 0; attempt < 50 && delivered == null; attempt++) {   // first sends may hit the dead socket
                    one.send(2, new Message.VoteReply(7, true));
                    Received received = at2.poll(200, TimeUnit.MILLISECONDS);
                    delivered = received == null ? null : received.message();
                }
                assertThat(delivered).isEqualTo(new Message.VoteReply(7, true));
            }
        }
    }

    @Test
    void sendingToAnUnknownOrDownPeerIsANoOp() throws Exception {
        try (TcpTransport one = new TcpTransport(1, 0, Map.of(2, new InetSocketAddress("127.0.0.1", freePort())), (f, m) -> { })) {
            one.send(3, new Message.VoteReply(1, true));
            for (int i = 0; i < 10_000; i++) one.send(2, new Message.VoteReply(1, true));   // bounded queue: drops
        }
    }
}
