package io.kestra.plugin.deel.documents;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

// Loopback proxy that records CONNECT targets and refuses them (502); any other request gets the canned JSON.
final class ConnectRecordingProxy implements AutoCloseable {

    private final ServerSocket server;
    private final String json;
    private final List<String> connectTargets = new CopyOnWriteArrayList<>();

    ConnectRecordingProxy(String json) throws IOException {
        this.json = json;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var acceptor = new Thread(this::acceptLoop, "connect-recording-proxy");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return server.getLocalPort();
    }

    List<String> connectTargets() {
        return connectTargets;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                var socket = server.accept();
                var handler = new Thread(() -> handle(socket));
                handler.setDaemon(true);
                handler.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            var requestLine = reader.readLine();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                // skip headers
            }
            byte[] response;
            if (requestLine != null && requestLine.startsWith("CONNECT ")) {
                connectTargets.add(requestLine.split(" ")[1]);
                response = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            } else {
                var body = json.getBytes(StandardCharsets.UTF_8);
                var head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                response = new byte[head.length() + body.length];
                System.arraycopy(head.getBytes(StandardCharsets.US_ASCII), 0, response, 0, head.length());
                System.arraycopy(body, 0, response, head.length(), body.length);
            }
            socket.getOutputStream().write(response);
            socket.getOutputStream().flush();
        } catch (IOException ignored) {
            // the client may hang up first
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
