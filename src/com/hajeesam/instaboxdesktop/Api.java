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

    /** Desktop lifecycle: action status | install | start. */
    static JSONObject desktopAction(String token, String machineId, String action) throws Exception {
        JSONObject body = new JSONObject();
        body.put("action", action);
        return postJson(token, "/v1/machines/" + machineId + "/desktop", body, null);
    }

    /** Real VNC viewer link (dashboard noVNC). viewOnly=false = full control. */
    static JSONObject desktopStream(String token, String machineId, int ttlSeconds,
                                    boolean viewOnly) throws Exception {
        JSONObject body = new JSONObject();
        body.put("ttlSeconds", ttlSeconds);
        body.put("viewOnly", viewOnly);
        return postJson(token, "/v1/machines/" + machineId + "/desktop/stream", body, null);
    }

    /** Revoke every desktop link of the machine and end their sessions. */
    static void revokeStream(String token, String machineId) throws Exception {
        request(token, "DELETE", "/v1/machines/" + machineId + "/desktop/stream", null, null);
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

    /**
     * One desktop frame as JPEG bytes, in ONE API request: scrot runs in
     * the box (measured ~10 ms in-box) and returns base64 in the exec
     * response. The old two-request version (exec + file download)
     * doubled frame latency. -p includes the mouse cursor, like VNC.
     * Desktop size varies per box; the bitmap size is the truth.
     */
    static byte[] screenshot(String token, String machineId, int quality) throws Exception {
        JSONObject r = exec(token, machineId,
                "DISPLAY=:1 scrot -p -o -q " + quality + " /tmp/shot.jpg && base64 -w0 /tmp/shot.jpg");
        return decodeFrame(r.optString("stdout"));
    }

    private static byte[] decodeFrame(String b64) {
        if (b64 == null) return null;
        String s = b64.trim();
        if (s.length() < 100) return null;
        try {
            return android.util.Base64.decode(s, android.util.Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Run a desktop action and return a fresh frame showing its effect,
     * in ONE API request. The action's exit code rides in the first
     * stdout line ("RC=n") so failures still surface. Measured on a
     * real box: in-box work is tens of ms; latency is the API round
     * trip, so one request per action+frame is the fastest possible
     * through this API. NOTE: never use xdotool mousemove --sync here:
     * over a Chrome window it stalls ~15 s in-box (measured), which
     * made clicks feel frozen.
     */
    private static byte[] actionWithFrame(String token, String machineId, String actionCmd,
                                          int quality) throws Exception {
        String cmd = actionCmd + "; echo RC=$?; sleep 0.12; "
                + "DISPLAY=:1 scrot -p -o -q " + quality + " /tmp/shot.jpg >/dev/null 2>&1 "
                + "&& base64 -w0 /tmp/shot.jpg";
        JSONObject r = exec(token, machineId, cmd);
        String out = r.optString("stdout");
        int nl = out.indexOf('\n');
        String first = nl >= 0 ? out.substring(0, nl).trim() : out.trim();
        if (first.startsWith("RC=")) {
            int rc = 0;
            try { rc = Integer.parseInt(first.substring(3)); } catch (NumberFormatException ignored) {}
            if (rc != 0) throw new Exception("Perintah di box gagal (" + rc + ")");
            return decodeFrame(nl >= 0 ? out.substring(nl + 1) : "");
        }
        return decodeFrame(out);
    }

    /** Click (optionally holding Ctrl/Alt); returns frame after the click. */
    static byte[] click(String token, String machineId, int x, int y, int button, int repeat,
                        boolean ctrl, boolean alt, int quality) throws Exception {
        StringBuilder cmd = new StringBuilder("DISPLAY=:1 xdotool");
        if (ctrl) cmd.append(" keydown ctrl");
        if (alt) cmd.append(" keydown alt");
        cmd.append(" mousemove ").append(x).append(' ').append(y);
        cmd.append(repeat > 1 ? " click --repeat " + repeat + " " + button : " click " + button);
        if (alt) cmd.append(" keyup alt");
        if (ctrl) cmd.append(" keyup ctrl");
        return actionWithFrame(token, machineId, cmd.toString(), quality);
    }

    static void mouseDown(String token, String machineId, int x, int y, int button) throws Exception {
        exec(token, machineId, "DISPLAY=:1 xdotool mousemove " + x + " " + y + " mousedown " + button);
    }

    static void mouseMove(String token, String machineId, int x, int y) throws Exception {
        exec(token, machineId, "DISPLAY=:1 xdotool mousemove " + x + " " + y);
    }

    /** End a drag; returns frame after mouse-up. */
    static byte[] mouseUp(String token, String machineId, int x, int y, int button,
                          int quality) throws Exception {
        return actionWithFrame(token, machineId,
                "DISPLAY=:1 xdotool mousemove " + x + " " + y + " mouseup " + button, quality);
    }

    /** Type text; returns frame after typing. */
    static byte[] typeText(String token, String machineId, String text, int quality) throws Exception {
        return actionWithFrame(token, machineId,
                "DISPLAY=:1 xdotool type -- " + shellQuote(text), quality);
    }

    /** Press a key (keysym or combo like ctrl+c); returns frame after. */
    static byte[] key(String token, String machineId, String keysym, int quality) throws Exception {
        return actionWithFrame(token, machineId, "DISPLAY=:1 xdotool key " + keysym, quality);
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\''") + "'";
    }
}
