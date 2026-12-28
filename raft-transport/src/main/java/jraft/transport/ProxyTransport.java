package jraft.transport;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fault-injecting TCP proxy for real-network chaos (ARCHITECTURE.md section 7, iptables-free).
 * A node's link to a peer is pointed at the proxy instead of the peer; the proxy forwards frames
 * to the real peer and can, at runtime:
 * <ul>
 *   <li>{@link #partition(boolean)}: cut all connections and refuse new ones (a network split),</li>
 *   <li>{@link #setDropProbability(double)}: drop individual frames (lossy link),</li>
 *   <li>{@link #setDelayMillis(int)}: delay every frame (slow link).</li>
 * </ul>
 * The proxy understands the {@link Frames} length prefix, so it drops whole messages, never half
 * of one (a half message would just make the receiver close the connection).
 */
public final class ProxyTransport implements Closeable {
    private final ServerSocket server;
    private final InetSocketAddress target;
    private final Random random;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile boolean partitioned;
    private volatile double dropProbability;
    private volatile int delayMillis;
    private volatile boolean closed;

    public ProxyTransport(int listenPort, InetSocketAddress target, long seed) throws IOException {
        this.target = target;
        this.random = new Random(seed);
        this.server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(listenPort));
        Thread acceptor = new Thread(this::acceptLoop, "proxy-" + server.getLocalPort() + "-to-" + target.getPort());
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public int port() { return server.getLocalPort(); }
    public InetSocketAddress target() { return target; }
    public boolean partitioned() { return partitioned; }

    /** true: close every connection now and refuse new ones until healed. */
    public void partition(boolean on) {
        partitioned = on;
        if (on) for (Socket socket : List.copyOf(sockets)) TcpTransport.closeQuietly(socket);
    }

    public void setDropProbability(double probability) { dropProbability = probability; }
    public void setDelayMillis(int millis) { delayMillis = millis; }

    /** Back to a perfect link. */
    public void heal() {
        partitioned = false;
        dropProbability = 0;
        delayMillis = 0;
    }

    @Override
    public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { /* closing */ }
        for (Socket socket : List.copyOf(sockets)) TcpTransport.closeQuietly(socket);
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket client = server.accept();
                if (partitioned) {
                    TcpTransport.closeQuietly(client);
                    continue;
                }
                Thread pump = new Thread(() -> pump(client), "proxy-pump-" + server.getLocalPort());
                pump.setDaemon(true);
                pump.start();
            } catch (IOException error) {
                if (!closed) TcpTransport.sleep(20);
            }
        }
    }

    /** Raft links are one-way (requests and replies travel on separate connections), so one pump suffices. */
    private void pump(Socket client) {
        Socket upstream = new Socket();
        sockets.add(client);
        sockets.add(upstream);
        try (client; upstream) {
            client.setTcpNoDelay(true);
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress(target.getHostString(), target.getPort()), 500);
            DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(upstream.getOutputStream()));
            while (!closed && !partitioned) {
                byte[] frame = Frames.read(in);
                if (dropProbability > 0 && nextDouble() < dropProbability) continue;
                int delay = delayMillis;
                if (delay > 0) TcpTransport.sleep(delay);
                Frames.write(out, frame);
                if (in.available() == 0) out.flush();
            }
        } catch (IOException ended) {
            // either side closed, or we were partitioned
        } finally {
            sockets.remove(client);
            sockets.remove(upstream);
        }
    }

    private synchronized double nextDouble() { return random.nextDouble(); }
}
