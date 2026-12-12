package com.hajeesam.instaboxdesktop;

import android.content.res.AssetManager;
import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Tiny localhost WebSocket proxy: bundled noVNC connects to
 * ws://127.0.0.1:<port>/websockify, this proxy opens the official
 * InstaBox VNC WebSocket (wss://api.instabox.sh/v1/machines/{id}/vnc)
 * adding the account's X-API-Key header — something a browser
 * WebSocket cannot do — then pipes raw frames both ways. Client
 * frames arrive masked (valid upstream), server frames arrive
 * unmasked (valid for the client), so no frame rewriting is needed.
 * The token never leaves the phone except to api.instabox.sh.
 */
final class WsProxy {
    private final String token;
    private final String machineId;
    private final AssetManager assets;
    volatile String lastStatus = "";
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private ServerSocket server;
    private volatile boolean running;
    int port;

    WsProxy(String token, String machineId, AssetManager assets) {
        this.token = token;
        this.machineId = machineId;
        this.assets = assets;
    }

    void start() throws IOException {
        server = new ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        running = true;
        pool.execute(() -> {
            while (running) {
                try {
                    Socket client = server.accept();
                    pool.execute(() -> handle(client));
                } catch (IOException e) {
                    if (running) {
                        // transient accept failure; keep listening
                    }
                }
            }
        });
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setTcpNoDelay(true);
            InputStream cin = new BufferedInputStream(client.getInputStream());
            OutputStream cout = client.getOutputStream();
            String request = readHeaders(cin);
            String key = header(request, "sec-websocket-key");
            if (key == null) {
                serveStatic(request, cout);
                client.close();
                return;
            }
            String protocol = header(request, "sec-websocket-protocol");
            SSLSocket tls = (SSLSocket) SSLSocketFactory.getDefault()
                    .createSocket("api.instabox.sh", 443);
            tls.setTcpNoDelay(true);
            tls.startHandshake();
            upstream = tls;
            OutputStream uout = tls.getOutputStream();
            InputStream uin = new BufferedInputStream(tls.getInputStream());
            String wsKey = Base64.encodeToString(new byte[16], Base64.NO_WRAP);
            String upgrade = "GET /v1/machines/" + machineId + "/vnc HTTP/1.1\r\n"
                    + "Host: api.instabox.sh\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Protocol: binary\r\n"
                    + "X-API-Key: " + token + "\r\n\r\n";
            uout.write(upgrade.getBytes(StandardCharsets.UTF_8));
            uout.flush();
            String response = readHeaders(uin);
            if (response.contains(" 409")) {
                try {
                    Api.desktopAction(token, machineId, "start");
                } catch (Exception ignored) {
                }
                upstream.close();
                tls = (SSLSocket) SSLSocketFactory.getDefault()
                        .createSocket("api.instabox.sh", 443);
                tls.setTcpNoDelay(true);
                tls.startHandshake();
                upstream = tls;
                uout = tls.getOutputStream();
                uin = new BufferedInputStream(tls.getInputStream());
                uout.write(upgrade.getBytes(StandardCharsets.UTF_8));
                uout.flush();
                response = readHeaders(uin);
            }
            lastStatus = response.split("\r\n")[0];
            if (!response.contains(" 101")) {
                String status = response.split("\r\n")[0];
                byte[] body = ("VNC upstream refused: " + status).getBytes(StandardCharsets.UTF_8);
                cout.write(("HTTP/1.1 502 Bad Gateway\r\nContent-Length: " + body.length
                        + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                cout.write(body);
                cout.flush();
                client.close();
                upstream.close();
                return;
            }

            String accept = Base64.encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                            .getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
            StringBuilder handshake = new StringBuilder()
                    .append("HTTP/1.1 101 Switching Protocols\r\n")
                    .append("Upgrade: websocket\r\n")
                    .append("Connection: Upgrade\r\n")
                    .append("Sec-WebSocket-Accept: ").append(accept).append("\r\n");
            if (protocol != null && protocol.toLowerCase(Locale.US).contains("binary")) {
                handshake.append("Sec-WebSocket-Protocol: binary\r\n");
            }
            handshake.append("\r\n");
            cout.write(handshake.toString().getBytes(StandardCharsets.UTF_8));
            cout.flush();

            final Socket up = upstream;
            final InputStream upIn = uin;
            pool.execute(() -> pipe(upIn, cout, client, up));
            pipe(cin, uout, up, client);
        } catch (Exception e) {
            try { client.close(); } catch (IOException ignored) {}
            if (upstream != null) {
                try { upstream.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void serveStatic(String request, OutputStream out) throws IOException {
        String firstLine = request.split("\r\n")[0];
        String[] parts = firstLine.split(" ");
        String path = parts.length > 1 ? parts[1] : "/";
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        if (path.equals("/")) path = "/vnc.html";
        String assetPath = "novnc" + path;
        try (InputStream in = assets.open(assetPath)) {
            byte[] data = in.readAllBytes();
            String type = path.endsWith(".html") ? "text/html"
                    : path.endsWith(".js") ? "text/javascript"
                    : path.endsWith(".css") ? "text/css"
                    : path.endsWith(".svg") ? "image/svg+xml"
                    : path.endsWith(".png") ? "image/png"
                    : "application/octet-stream";
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + data.length
                    + "\r\nCache-Control: no-store\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(data);
            out.flush();
        } catch (IOException e) {
            byte[] body = "not found".getBytes(StandardCharsets.UTF_8);
            out.write(("HTTP/1.1 404 Not Found\r\nContent-Length: " + body.length
                    + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
        }
    }

    private void pipe(InputStream in, OutputStream out, Socket a, Socket b) {
        byte[] buf = new byte[65536];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try { a.close(); } catch (IOException ignored) {}
            try { b.close(); } catch (IOException ignored) {}
        }
    }

    private String readHeaders(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int matched = 0;
        int c;
        while ((c = in.read()) >= 0) {
            sb.append((char) c);
            if (c == '\r' || c == '\n') {
                matched++;
                if (matched == 4) break;
            } else {
                matched = 0;
            }
            if (sb.length() > 65536) break;
        }
        return sb.toString();
    }

    private String header(String headers, String name) {
        for (String line : headers.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }
}
