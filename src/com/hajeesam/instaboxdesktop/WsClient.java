package com.hajeesam.instaboxdesktop;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal RFC 6455 WebSocket client over TLS, just enough for the
 * InstaBox VNC endpoint (binary messages both ways, server pings).
 * Plain Java, no dependencies. Client frames are masked as required.
 */
class WsClient {

    interface Listener {
        void onBinary(byte[] data);
        void onPong(byte[] data);
        void onClosed(String reason);
    }

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private final Object sendLock = new Object();
    private volatile boolean open;
    private Listener listener;

    int httpStatus;
    String httpBody = "";

    /** Returns true on 101 Switching Protocols; false with httpStatus/body set otherwise. */
    boolean connect(String host, String path, String apiKey, Listener l) throws Exception {
        listener = l;
        socket = SSLSocketFactory.getDefault().createSocket(host, 443);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(20000);
        in = new BufferedInputStream(socket.getInputStream(), 65536);
        out = new BufferedOutputStream(socket.getOutputStream());

        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "X-API-Key: " + apiKey + "\r\n"
                + "\r\n";
        out.write(req.getBytes(StandardCharsets.UTF_8));
        out.flush();

        String headers = readHeaders();
        String firstLine = headers.split("\r\n")[0];
        String[] parts = firstLine.split(" ");
        httpStatus = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        if (httpStatus != 101) {
            httpBody = readBody(headers);
            closeSocket();
            return false;
        }
        socket.setSoTimeout(0);
        open = true;
        Thread reader = new Thread(this::readLoop, "ws-reader");
        reader.setDaemon(true);
        reader.start();
        return true;
    }

    private String readHeaders() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < 4) {
            int b = in.read();
            if (b < 0) throw new IOException("Koneksi tertutup saat handshake");
            buf.write(b);
            matched = (b == end[matched]) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (buf.size() > 65536) throw new IOException("Header terlalu besar");
        }
        return buf.toString("UTF-8");
    }

    private String readBody(String headers) {
        try {
            int len = -1;
            for (String line : headers.split("\r\n")) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    len = Integer.parseInt(line.substring(15).trim());
                }
            }
            if (len <= 0) return "";
            byte[] body = new byte[Math.min(len, 8192)];
            int off = 0;
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) break;
                off += n;
            }
            return new String(body, 0, off, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private void readLoop() {
        String reason = "Koneksi VNC tertutup";
        try {
            ByteArrayOutputStream fragment = null;
            while (open) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7f;
                if (len == 126) len = (readByte() << 8) | readByte();
                else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
                }
                byte[] mask = masked ? readExact(4) : null;
                byte[] payload = readExact((int) len);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }
                switch (opcode) {
                    case 9: // ping -> pong
                        sendFrame(10, payload);
                        break;
                    case 10: // pong
                        listener.onPong(payload);
                        break;
                    case 8: // close
                        if (payload.length > 2) {
                            reason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                        }
                        open = false;
                        break;
                    case 0: // continuation
                        if (fragment != null) {
                            fragment.write(payload);
                            if (fin) {
                                listener.onBinary(fragment.toByteArray());
                                fragment = null;
                            }
                        }
                        break;
                    default: // binary / text
                        if (fin) {
                            listener.onBinary(payload);
                        } else {
                            fragment = new ByteArrayOutputStream();
                            fragment.write(payload);
                        }
                        break;
                }
            }
        } catch (Exception e) {
            if (open) reason = "Koneksi VNC putus: " + e.getMessage();
        } finally {
            boolean wasOpen = open;
            open = false;
            closeSocket();
            if (wasOpen || listener != null) listener.onClosed(reason);
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("EOF");
        return b;
    }

    private byte[] readExact(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("EOF");
            off += r;
        }
        return buf;
    }

    void sendBinary(byte[] data) throws IOException {
        sendFrame(2, data);
    }

    void sendPing(byte[] data) throws IOException {
        sendFrame(9, data);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        synchronized (sendLock) {
            if (!open && opcode != 8) throw new IOException("WebSocket belum tersambung");
            byte[] mask = new byte[4];
            new SecureRandom().nextBytes(mask);
            ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
            frame.write(0x80 | opcode);
            int len = payload.length;
            if (len < 126) {
                frame.write(0x80 | len);
            } else if (len < 65536) {
                frame.write(0x80 | 126);
                frame.write((len >> 8) & 0xff);
                frame.write(len & 0xff);
            } else {
                frame.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) frame.write((len >> (8 * i)) & 0xff);
            }
            frame.write(mask);
            for (int i = 0; i < len; i++) frame.write(payload[i] ^ mask[i & 3]);
            out.write(frame.toByteArray());
            out.flush();
        }
    }

    boolean isOpen() {
        return open;
    }

    void close() {
        boolean wasOpen = open;
        open = false;
        if (wasOpen) {
            try { sendFrame(8, new byte[0]); } catch (Exception ignored) {}
        }
        closeSocket();
    }

    private void closeSocket() {
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
    }
}
