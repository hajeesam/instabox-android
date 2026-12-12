package com.hajeesam.instaboxdesktop;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/**
 * Minimal InstaBox REST API client (https://api.instabox.sh).
 * Auth: X-API-Key header. The API has no desktop endpoint, so the desktop
 * view is a screenshot taken inside the box via exec (scrot on DISPLAY=:1)
 * and fetched through the files endpoint; control goes through xdotool.
 */
final class Api {
    static final String BASE = "https://api.instabox.sh";

    static final class ApiException extends Exception {
        final int status;
        final String body;

        ApiException(int status, String body) {
            super("HTTP " + status + ": " + body);
            this.status = status;
            this.body = body;
        }
    }

    private Api() {
    }

    private static HttpURLConnection open(String token, String method, String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("X-API-Key", token);
        c.setRequestProperty("Accept", "application/json");
        return c;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static byte[] request(String token, String method, String path,
                                  JSONObject body, Map<String, String> headers) throws Exception {
        HttpURLConnection c = open(token, method, path);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null) {
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(payload.length);
            OutputStream os = c.getOutputStream();
            os.write(payload);
            os.close();
        }
        int status = c.getResponseCode();
        InputStream in = status >= 200 && status < 300 ? c.getInputStream() : c.getErrorStream();
        byte[] data = in != null ? readAll(in) : new byte[0];
        if (status < 200 || status >= 300) {
            throw new ApiException(status, new String(data, StandardCharsets.UTF_8));
        }
        return data;
    }

    static JSONObject getJson(String token, String path) throws Exception {
        return new JSONObject(new String(request(token, "GET", path, null, null), StandardCharsets.UTF_8));
    }

    static JSONObject postJson(String token, String path, JSONObject body,
                               Map<String, String> headers) throws Exception {
        byte[] data = request(token, "POST", path, body, headers);
        String text = new String(data, StandardCharsets.UTF_8).trim();
        return text.isEmpty() ? new JSONObject() : new JSONObject(text);
    }

    static byte[] getBytes(String token, String path) throws Exception {
        return request(token, "GET", path, null, null);
    }

    // ------------------------------------------------------------- account -

    static JSONObject me(String token) throws Exception {
        return getJson(token, "/v1/me");
    }

    static JSONObject machines(String token) throws Exception {
        return getJson(token, "/v1/machines");
    }

    static void resume(String token, String machineId) throws Exception {
        Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Idempotency-Key", UUID.randomUUID().toString());
        postJson(token, "/v1/machines/" + machineId + "/resume", new JSONObject(), headers);
    }

    // ------------------------------------------------------------- desktop -

    static JSONObject exec(String token, String machineId, String cmd) throws Exception {
        JSONObject body = new JSONObject();
        body.put("cmd", cmd);
        JSONObject r = postJson(token, "/v1/machines/" + machineId + "/exec", body, null);
        // Surface box-side failures (missing xdotool, wrong DISPLAY, ...)
        // instead of silently pretending the command worked.
        if (r.optBoolean("timedOut")) throw new Exception("Perintah di box timeout");
        if (r.optBoolean("oomKilled")) throw new Exception("Box kehabisan memori (OOM)");
        int exit = r.optInt("exitCode", 0);
        if (exit != 0) {
            String err = r.optString("stderr").trim();
            throw new Exception("Perintah di box gagal (" + exit + ")"
                    + (err.isEmpty() ? "" : ": " + err));
        }
        return r;
    }

    /** One desktop frame as JPEG bytes (1920x1080, ~80 KB at quality 70). */
    static byte[] screenshot(String token, String machineId, int quality) throws Exception {
        // -p includes the mouse cursor so taps visibly move it, like VNC.
        JSONObject r = exec(token, machineId, "DISPLAY=:1 scrot -p -o -q " + quality + " /tmp/shot.jpg");
        if (r.optInt("exitCode", -1) != 0) {
            throw new Exception("scrot gagal: " + r.optString("stderr"));
        }
        return getBytes(token, "/v1/machines/" + machineId + "/files/content?path=/tmp/shot.jpg");
    }

    static void click(String token, String machineId, int x, int y, int button, int repeat) throws Exception {
        click(token, machineId, x, y, button, repeat, false, false);
    }

    /** Click, optionally holding Ctrl/Alt (for ctrl+click etc.). */
    static void click(String token, String machineId, int x, int y, int button, int repeat,
                      boolean ctrl, boolean alt) throws Exception {
        StringBuilder cmd = new StringBuilder("DISPLAY=:1 xdotool");
        if (ctrl) cmd.append(" keydown ctrl");
        if (alt) cmd.append(" keydown alt");
        cmd.append(" mousemove --sync ").append(x).append(' ').append(y);
        cmd.append(repeat > 1 ? " click --repeat " + repeat + " " + button : " click " + button);
        if (alt) cmd.append(" keyup alt");
        if (ctrl) cmd.append(" keyup ctrl");
        exec(token, machineId, cmd.toString());
    }

    static void mouseDown(String token, String machineId, int x, int y, int button) throws Exception {
        exec(token, machineId, "DISPLAY=:1 xdotool mousemove --sync " + x + " " + y + " mousedown " + button);
    }

    static void mouseMove(String token, String machineId, int x, int y) throws Exception {
        exec(token, machineId, "DISPLAY=:1 xdotool mousemove --sync " + x + " " + y);
    }

    static void mouseUp(String token, String machineId, int x, int y, int button) throws Exception {
        exec(token, machineId, "DISPLAY=:1 xdotool mousemove --sync " + x + " " + y + " mouseup " + button);
    }

    static void scroll(String token, String machineId, int x, int y, boolean down) throws Exception {
        // Button 4 = wheel up, 5 = wheel down. Repeat for a useful step.
        click(token, machineId, x, y, down ? 5 : 4, 5);
    }

    static void typeText(String token, String machineId, String text) throws Exception {
        exec(token, machineId, "DISPLAY=:1 xdotool type -- " + shellQuote(text));
    }

    static void key(String token, String machineId, String keysym) throws Exception {
        exec(token, machineId, "DISPLAY=:1 xdotool key " + keysym);
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
