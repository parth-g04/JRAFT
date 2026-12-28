package jraft.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jraft.transport.ProxyTransport;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

/**
 * A process hosting many {@link ProxyTransport} routes plus an HTTP control API, so a chaos script
 * can break links between separate server processes (docker-compose) without iptables.
 * <pre>
 * --route 1-2=7012:node2:7000   (node 1's messages to node 2: listen on 7012, forward to node2:7000)
 * --control-port 9000
 * GET /partition?node=2&on=true   cut every route to and from node 2 (on=false heals)
 * GET /lossy?p=0.1&delay=5        drop 10% of frames and delay each by 5 ms on all routes
 * GET /heal                        perfect links everywhere
 * GET /routes                      list routes and their state
 * </pre>
 */
public final class ProxyMain {
    private ProxyMain() { }

    public static void main(String[] args) throws Exception {
        Map<String, ProxyTransport> routes = new TreeMap<>();
        int controlPort = 9000;
        long seed = 1;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--route" -> {
                    String[] spec = args[++i].split("=", 2);              // 1-2=7012:node2:7000
                    String[] parts = spec[1].split(":");
                    routes.put(spec[0], new ProxyTransport(Integer.parseInt(parts[0]),
                            new InetSocketAddress(parts[1], Integer.parseInt(parts[2])), seed++));
                }
                case "--control-port" -> controlPort = Integer.parseInt(args[++i]);
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        HttpServer control = HttpServer.create(new InetSocketAddress(controlPort), 0);
        control.createContext("/partition", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI());
            String node = query.get("node");
            boolean on = Boolean.parseBoolean(query.getOrDefault("on", "true"));
            routes.forEach((name, proxy) -> {
                String[] ends = name.split("-");
                if (ends[0].equals(node) || ends[1].equals(node)) proxy.partition(on);
            });
            respond(exchange, "partition node " + node + " " + on + "\n");
        });
        control.createContext("/lossy", exchange -> {
            Map<String, String> query = query(exchange.getRequestURI());
            double p = Double.parseDouble(query.getOrDefault("p", "0"));
            int delay = Integer.parseInt(query.getOrDefault("delay", "0"));
            routes.values().forEach(proxy -> { proxy.setDropProbability(p); proxy.setDelayMillis(delay); });
            respond(exchange, "lossy p=" + p + " delay=" + delay + "ms\n");
        });
        control.createContext("/heal", exchange -> {
            routes.values().forEach(ProxyTransport::heal);
            respond(exchange, "healed\n");
        });
        control.createContext("/routes", exchange -> {
            StringBuilder body = new StringBuilder();
            routes.forEach((name, proxy) -> body.append(name).append(" :").append(proxy.port()).append(" -> ")
                    .append(proxy.target()).append(proxy.partitioned() ? " PARTITIONED" : "").append('\n'));
            respond(exchange, body.toString());
        });
        control.start();
        System.out.println("proxy up: " + routes.size() + " routes, control :" + controlPort);
        Thread.currentThread().join();
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> values = new TreeMap<>();
        if (uri.getQuery() == null) return values;
        for (String pair : uri.getQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            values.put(kv[0], kv.length > 1 ? kv[1] : "");
        }
        return values;
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
