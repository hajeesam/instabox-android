package com.hajeesam.instaboxdesktop;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.Inflater;

/**
 * Minimal RFB (VNC) client for the InstaBox desktop endpoint:
 * GET /v1/machines/{id}/vnc upgrades to a WebSocket carrying the RFB
 * stream (verified live: RFB 003.008, security None, ZRLE updates).
 * Encodings: ZRLE, CopyRect, Raw, DesktopSize, LastRect.
 * Pixel format: 32bpp depth 24, little-endian, R/G/B shifts 16/8/0,
 * so wire bytes are B,G,R(,pad) and ZRLE CPIXELs are 3 bytes B,G,R.
 */
class RfbClient implements WsClient.Listener {

    interface Listener {
        /** Framebuffer ready (first frame or after resize). */
        void onFramebuffer(Bitmap bitmap);
        /** Framebuffer contents changed; invalidate the view. */
        void onUpdate();
        void onClipboard(String text);
        void onCursor(Bitmap bitmap, int hotspotX, int hotspotY);
        void onClosed(String reason);
    }

    private final Listener listener;
    private WsClient ws;
    private PipedInputStream rfbIn;
    private PipedOutputStream rfbOut;
    private volatile boolean running;
    private volatile boolean paused;
    private Bitmap framebuffer;
    private Inflater inflater;
    private int fbWidth;
    private int fbHeight;

    int httpStatus;
    String httpBody = "";
    volatile long rttMs = -1;
    volatile long updateCount;
    volatile long lastUpdateBytes;
    volatile long decodeMsAvg;
    volatile int dirtyL, dirtyT, dirtyR, dirtyB;
    private long updateBytesAcc;
    private volatile long pingSentMs;

    RfbClient(Listener listener) {
        this.listener = listener;
    }

    /**
     * Connect and start the RFB loop on a background thread.
     * Returns false when the HTTP upgrade was refused (httpStatus set,
     * e.g. 409 desktop_not_running) so the caller can start the
     * desktop and retry, or fall back to screenshot mode.
     */
    boolean connect(String token, String machineId) throws Exception {
        rfbIn = new PipedInputStream(262144);
        rfbOut = new PipedOutputStream(rfbIn);
        ws = new WsClient();
        boolean ok = ws.connect("api.instabox.sh",
                "/v1/machines/" + machineId + "/vnc", token, this);
        httpStatus = ws.httpStatus;
        httpBody = ws.httpBody;
        if (!ok) return false;
        running = true;
        Thread t = new Thread(this::rfbLoop, "rfb");
        t.setDaemon(true);
        t.start();
        return true;
    }

    boolean isRunning() {
        return running && ws != null && ws.isOpen();
    }

    void setPaused(boolean p) {
        paused = p;
        if (!p && running) {
            try { requestUpdate(false); } catch (Exception ignored) {}
        }
    }

    void close() {
        running = false;
        if (ws != null) ws.close();
        try { if (rfbOut != null) rfbOut.close(); } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------ WsClient -

    @Override
    public void onBinary(byte[] data) {
        try {
            rfbOut.write(data);
            rfbOut.flush();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void onPong(byte[] data) {
        if (pingSentMs > 0) rttMs = System.currentTimeMillis() - pingSentMs;
    }

    void ping() {
        if (!isRunning()) return;
        pingSentMs = System.currentTimeMillis();
        try { ws.sendPing(new byte[]{1}); } catch (Exception ignored) {}
    }

    @Override
    public void onClosed(String reason) {
        boolean wasRunning = running;
        running = false;
        try { if (rfbOut != null) rfbOut.close(); } catch (Exception ignored) {}
        if (wasRunning) listener.onClosed(reason);
    }

    // --------------------------------------------------------------- input -

    void pointer(int x, int y, int buttonMask) {
        byte[] msg = new byte[6];
        msg[0] = 5;
        msg[1] = (byte) buttonMask;
        msg[2] = (byte) (x >> 8);
        msg[3] = (byte) x;
        msg[4] = (byte) (y >> 8);
        msg[5] = (byte) y;
        send(msg);
    }

    void key(int keysym, boolean down) {
        byte[] msg = new byte[8];
        msg[0] = 4;
        msg[1] = (byte) (down ? 1 : 0);
        msg[4] = (byte) (keysym >> 24);
        msg[5] = (byte) (keysym >> 16);
        msg[6] = (byte) (keysym >> 8);
        msg[7] = (byte) keysym;
        send(msg);
    }

    void keyTap(int keysym) {
        key(keysym, true);
        key(keysym, false);
    }

    void typeText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int keysym;
            if (c == '\n') keysym = 0xff0d;
            else if (c == '\t') keysym = 0xff09;
            else if (c < 0x100) keysym = c;
            else keysym = 0x01000000 + c;
            keyTap(keysym);
        }
    }

    void sendClipboard(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream msg = new ByteArrayOutputStream(bytes.length + 8);
        msg.write(6);
        msg.write(0); msg.write(0); msg.write(0);
        msg.write((bytes.length >> 24) & 0xff);
        msg.write((bytes.length >> 16) & 0xff);
        msg.write((bytes.length >> 8) & 0xff);
        msg.write(bytes.length & 0xff);
        try { msg.write(bytes); } catch (IOException ignored) {}
        send(msg.toByteArray());
    }

    private void send(byte[] msg) {
        if (!running || ws == null) return;
        try {
            ws.sendBinary(msg);
        } catch (Exception ignored) {
        }
    }

    // ----------------------------------------------------------------- RFB -

    private void rfbLoop() {
        try {
            handshake();
            requestUpdate(false);
            while (running) {
                int type = readByte();
                switch (type) {
                    case 0: {
                        long t0 = System.currentTimeMillis();
                        readFramebufferUpdate();
                        long dt = System.currentTimeMillis() - t0;
                        decodeMsAvg = decodeMsAvg == 0 ? dt : (decodeMsAvg * 3 + dt) / 4;
                        updateCount++;
                        listener.onUpdate();
                        break;
                    }
                    case 1: { // SetColourMapEntries
                        readExact(1);
                        readExact(2);
                        int n = readU16();
                        readExact(n * 6);
                        break;
                    }
                    case 2: // Bell
                        break;
                    case 3: { // ServerCutText
                        readExact(3);
                        int len = readU32();
                    updateBytesAcc += len;
                        byte[] text = readExact(len);
                        listener.onClipboard(new String(text, StandardCharsets.ISO_8859_1));
                        break;
                    }
                    default:
                        throw new IOException("Pesan RFB tidak dikenal: " + type);
                }
            }
        } catch (Exception e) {
            if (running) {
                running = false;
                listener.onClosed("VNC berhenti: " + e.getMessage());
            }
        }
    }

    private void handshake() throws Exception {
        byte[] banner = readExact(12);
        send(banner); // echo RFB 003.008
        int nSec = readByte();
        if (nSec == 0) {
            int len = readU32();
            throw new IOException(new String(readExact(len), StandardCharsets.UTF_8));
        }
        byte[] secTypes = readExact(nSec);
        boolean none = false;
        for (byte b : secTypes) if (b == 1) none = true;
        if (!none) throw new IOException("Server VNC minta password");
        send(new byte[]{1}); // security None
        int result = readU32();
        if (result != 0) throw new IOException("VNC menolak koneksi");
        send(new byte[]{1}); // shared
        fbWidth = readU16();
        fbHeight = readU16();
        readExact(16); // server pixel format
        int nameLen = readU32();
        readExact(nameLen);
        framebuffer = Bitmap.createBitmap(fbWidth, fbHeight, Bitmap.Config.ARGB_8888);
        inflater = new Inflater();
        // SetPixelFormat: 32bpp depth24 LE true-colour, shifts 16/8/0
        send(new byte[]{0, 0, 0, 0, 32, 24, 0, 1,
                0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0});
        // SetEncodings: ZRLE, CopyRect, Raw, DesktopSize, LastRect
        int[] encs = {16, 1, 0, -223, -224, -239};
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        msg.write(2);
        msg.write(0);
        msg.write((encs.length >> 8) & 0xff);
        msg.write(encs.length & 0xff);
        for (int e : encs) {
            msg.write((e >> 24) & 0xff);
            msg.write((e >> 16) & 0xff);
            msg.write((e >> 8) & 0xff);
            msg.write(e & 0xff);
        }
        send(msg.toByteArray());
        listener.onFramebuffer(framebuffer);
    }

    private void requestUpdate(boolean incremental) throws IOException {
        byte[] msg = new byte[10];
        msg[0] = 3;
        msg[1] = (byte) (incremental ? 1 : 0);
        msg[6] = (byte) (fbWidth >> 8);
        msg[7] = (byte) fbWidth;
        msg[8] = (byte) (fbHeight >> 8);
        msg[9] = (byte) fbHeight;
        if (ws != null) ws.sendBinary(msg);
    }

    private void readFramebufferUpdate() throws Exception {
        readExact(1);
        int nRects = readU16();
        // Pipeline: ask for the next update before decoding this one,
        // so network round-trip overlaps decode instead of adding to it.
        if (!paused) requestUpdate(true);
        dirtyL = Integer.MAX_VALUE;
        dirtyT = Integer.MAX_VALUE;
        dirtyR = 0;
        dirtyB = 0;
        updateBytesAcc = 0;
        for (int i = 0; i < nRects; i++) {
            int x = readU16();
            int y = readU16();
            int w = readU16();
            int h = readU16();
            int enc = readU32();
            if (enc >= 0) {
                dirtyL = Math.min(dirtyL, x);
                dirtyT = Math.min(dirtyT, y);
                dirtyR = Math.max(dirtyR, x + w);
                dirtyB = Math.max(dirtyB, y + h);
            }
            switch (enc) {
                case 0:
                    decodeRaw(x, y, w, h);
                    break;
                case 1: {
                    int sx = readU16();
                    int sy = readU16();
                    Bitmap region = Bitmap.createBitmap(framebuffer, sx, sy, w, h);
                    new Canvas(framebuffer).drawBitmap(region, x, y, null);
                    region.recycle();
                    break;
                }
                case 16:
                    decodeZrle(x, y, w, h);
                    break;
                case -223: { // DesktopSize
                    fbWidth = w;
                    fbHeight = h;
                    Bitmap resized = Bitmap.createBitmap(fbWidth, fbHeight, Bitmap.Config.ARGB_8888);
                    new Canvas(resized).drawBitmap(framebuffer, 0, 0, null);
                    framebuffer = resized;
                    listener.onFramebuffer(framebuffer);
                    requestUpdate(false);
                    break;
                }
                case -224: // LastRect
                    lastUpdateBytes = updateBytesAcc;
                    return;
                case -239: { // Cursor shape; rendered locally, moves instantly
                    byte[] px = readExact(w * h * 4);
                    byte[] mask = readExact(((w + 7) / 8) * h);
                    int[] pixels = new int[w * h];
                    for (int ci = 0; ci < pixels.length; ci++) {
                        int row = ci / w;
                        int col = ci % w;
                        boolean visible = w > 0 && h > 0
                                && ((mask[row * ((w + 7) / 8) + col / 8] >> (7 - (col % 8))) & 1) == 1;
                        int o = ci * 4;
                        pixels[ci] = (visible ? 0xff000000 : 0)
                                | ((px[o + 2] & 0xff) << 16)
                                | ((px[o + 1] & 0xff) << 8) | (px[o] & 0xff);
                    }
                    if (w > 0 && h > 0) {
                        Bitmap cursor = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        cursor.setPixels(pixels, 0, w, 0, 0, w, h);
                        listener.onCursor(cursor, x, y);
                    }
                    break;
                }
                default:
                    throw new IOException("Encoding VNC tidak didukung: " + enc);
            }
        }
    }

    private void decodeRaw(int x, int y, int w, int h) throws IOException {
        byte[] data = readExact(w * h * 4);
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            int o = i * 4;
            pixels[i] = 0xff000000 | ((data[o + 2] & 0xff) << 16)
                    | ((data[o + 1] & 0xff) << 8) | (data[o] & 0xff);
        }
        framebuffer.setPixels(pixels, 0, w, x, y, w, h);
    }

    // ZRLE: persistent zlib stream, 64x64 tiles, CPIXEL = 3 bytes B,G,R.
    private void decodeZrle(int x, int y, int w, int h) throws Exception {
        int len = readU32();
        byte[] compressed = readExact(len);
        inflater.setInput(compressed);
        ByteArrayOutputStream out = new ByteArrayOutputStream(w * h * 3);
        byte[] chunk = new byte[65536];
        while (!inflater.needsInput()) {
            int n = inflater.inflate(chunk);
            if (n == 0) break;
            out.write(chunk, 0, n);
        }
        byte[] data = out.toByteArray();
        int[] pos = {0};
        int[] pixels = new int[w * h];
        for (int ty = 0; ty < h; ty += 64) {
            int th = Math.min(64, h - ty);
            for (int tx = 0; tx < w; tx += 64) {
                int tw = Math.min(64, w - tx);
                decodeZrleTile(data, pos, pixels, w, tx, ty, tw, th);
            }
        }
        framebuffer.setPixels(pixels, 0, w, x, y, w, h);
    }

    private int cpixel(byte[] data, int[] pos) {
        int b = data[pos[0]++] & 0xff;
        int g = data[pos[0]++] & 0xff;
        int r = data[pos[0]++] & 0xff;
        return 0xff000000 | (r << 16) | (g << 8) | b;
    }

    private int runLength(byte[] data, int[] pos) {
        int len = 1;
        int b;
        do {
            b = data[pos[0]++] & 0xff;
            len += b;
        } while (b == 255);
        return len;
    }

    private void decodeZrleTile(byte[] data, int[] pos, int[] pixels, int stride,
                                int tx, int ty, int tw, int th) {
        int sub = data[pos[0]++] & 0xff;
        if (sub == 0) { // raw
            for (int row = 0; row < th; row++) {
                int base = (ty + row) * stride + tx;
                for (int col = 0; col < tw; col++) pixels[base + col] = cpixel(data, pos);
            }
        } else if (sub == 1) { // solid
            int color = cpixel(data, pos);
            for (int row = 0; row < th; row++) {
                int base = (ty + row) * stride + tx;
                for (int col = 0; col < tw; col++) pixels[base + col] = color;
            }
        } else if (sub >= 2 && sub <= 16) { // packed palette
            int[] palette = new int[sub];
            for (int i = 0; i < sub; i++) palette[i] = cpixel(data, pos);
            int bpp = sub == 2 ? 1 : (sub <= 4 ? 2 : 4);
            int mask = (1 << bpp) - 1;
            for (int row = 0; row < th; row++) {
                int base = (ty + row) * stride + tx;
                int bits = 0;
                int cur = 0;
                for (int col = 0; col < tw; col++) {
                    if (bits == 0) {
                        cur = data[pos[0]++] & 0xff;
                        bits = 8;
                    }
                    bits -= bpp;
                    pixels[base + col] = palette[(cur >> bits) & mask];
                }
            }
        } else if (sub == 128) { // plain RLE
            int idx = 0;
            int total = tw * th;
            while (idx < total) {
                int color = cpixel(data, pos);
                int run = runLength(data, pos);
                for (int i = 0; i < run && idx < total; i++, idx++) {
                    pixels[(ty + idx / tw) * stride + tx + (idx % tw)] = color;
                }
            }
        } else if (sub >= 129) { // palette RLE
            int size = sub - 128;
            int[] palette = new int[size];
            for (int i = 0; i < size; i++) palette[i] = cpixel(data, pos);
            int idx = 0;
            int total = tw * th;
            while (idx < total) {
                int index = data[pos[0]++] & 0xff;
                int run = 1;
                if ((index & 0x80) != 0) {
                    index &= 0x7f;
                    run = runLength(data, pos);
                }
                int color = palette[index];
                for (int i = 0; i < run && idx < total; i++, idx++) {
                    pixels[(ty + idx / tw) * stride + tx + (idx % tw)] = color;
                }
            }
        }
    }

    // ------------------------------------------------------------ stream io -

    private int readByte() throws IOException {
        int b = rfbIn.read();
        if (b < 0) throw new IOException("EOF");
        return b;
    }

    private byte[] readExact(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = rfbIn.read(buf, off, n - off);
            if (r < 0) throw new IOException("EOF");
            off += r;
        }
        return buf;
    }

    private int readU16() throws IOException {
        return (readByte() << 8) | readByte();
    }

    private int readU32() throws IOException {
        return (readByte() << 24) | (readByte() << 16) | (readByte() << 8) | readByte();
    }
}
