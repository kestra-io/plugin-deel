package io.kestra.plugin.deel;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * In-process HTTP proxy bound to loopback. It answers 407 until it receives the expected
 * Proxy-Authorization, then serves the canned response itself (nothing is forwarded).
 */
public class Basic407ProxyServer implements AutoCloseable {

    public static final String USERNAME = "proxy-user";
    public static final String PASSWORD = "proxy-secret";

    public record Response(int status, String contentType, byte[] body) {
        public Response(String contentType, byte[] body) {
            this(200, contentType, body);
        }

        public static Response json(String body) {
            return new Response("application/json", body.getBytes(StandardCharsets.UTF_8));
        }
    }

    public record Seen(String requestUri, Map<String, String> headers) {
    }

    private final HttpServer server;
    private final String expectedAuthorization;
    private final List<Seen> authorized = new CopyOnWriteArrayList<>();
    private volatile int rejected;

    public Basic407ProxyServer(Function<String, Response> responder) throws IOException {
        this.expectedAuthorization = "Basic " + Base64.getEncoder()
            .encodeToString((USERNAME + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/", exchange -> handle(exchange, responder));
        this.server.start();
    }

    private void handle(HttpExchange exchange, Function<String, Response> responder) throws IOException {
        try (exchange) {
            var credentials = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            if (!expectedAuthorization.equals(credentials)) {
                rejected++;
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"test\"");
                exchange.sendResponseHeaders(407, -1);
                return;
            }

            var headers = new HashMap<String, String>();
            exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(), String.join(",", values)));
            var uri = exchange.getRequestURI().toString();
            authorized.add(new Seen(uri, headers));

            var response = responder.apply(uri);
            exchange.getResponseHeaders().add("Content-Type", response.contentType());
            exchange.sendResponseHeaders(response.status(), response.body().length);
            exchange.getResponseBody().write(response.body());
        }
    }

    public ProxyConfiguration configuration() {
        return configuration(PASSWORD);
    }

    public ProxyConfiguration configuration(String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue(InetAddress.getLoopbackAddress().getHostAddress()))
            .port(Property.ofValue(server.getAddress().getPort()))
            .username(Property.ofValue(USERNAME))
            .password(Property.ofValue(password))
            .build();
    }

    public List<Seen> authorized() {
        return authorized;
    }

    public int rejected() {
        return rejected;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
