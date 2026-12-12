package com.hajeesam.instaboxdesktop;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main screen = the selected account's live desktop.
 * Frames are screenshots taken inside the box (see Api), refreshed every
 * ~1.2 s while running and visible. Tap = click, double-tap = double
 * click, long-press = right click.
 */
public class MainActivity extends Activity {
    private static final int DESKTOP_W = 1920;
    private static final int DESKTOP_H = 1080;

    private Store store;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private Button btnAccount;
    private ImageView desktop;
    private LinearLayout overlay;
    private TextView overlayTitle;
    private TextView overlayMsg;
    private Button btnOverlayAction;
    private TextView statusText;
    private EditText inputText;

    private Store.Account current;
    private String machineState = "";
    private long cooldownUntilMs = 0;
    private long runStartedMs = 0;
    private int maxRunMinutes = 0;
    private boolean resumed = false;
    private boolean frameInFlight = false;
    private boolean stateInFlight = false;
    private Bitmap lastFrame = null;

    // ------------------------------------------------------------ lifecycle -

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        store = new Store(this);

        btnAccount = findViewById(R.id.btnAccount);
        desktop = findViewById(R.id.desktop);
        overlay = findViewById(R.id.overlay);
        overlayTitle = findViewById(R.id.overlayTitle);
        overlayMsg = findViewById(R.id.overlayMsg);
        btnOverlayAction = findViewById(R.id.btnOverlayAction);
        statusText = findViewById(R.id.statusText);
        inputText = findViewById(R.id.inputText);

        btnAccount.setOnClickListener(v -> showAccountList());
        findViewById(R.id.btnAdd).setOnClickListener(v -> showAddAccount());
        findViewById(R.id.btnRefresh).setOnClickListener(v -> {
            refreshState();
            scheduleFrame(0);
        });
        btnOverlayAction.setOnClickListener(v -> {
            if (current == null) showAddAccount();
            else resumeMachine();
        });
        findViewById(R.id.btnSend).setOnClickListener(v -> sendTypedText());
        inputText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedText();
                return true;
            }
            return false;
        });
        findViewById(R.id.btnEnter).setOnClickListener(v -> sendKey("Return"));
        findViewById(R.id.btnTab).setOnClickListener(v -> sendKey("Tab"));
        findViewById(R.id.btnEsc).setOnClickListener(v -> sendKey("Escape"));
        findViewById(R.id.btnScrollUp).setOnClickListener(v -> sendScroll(false));
        findViewById(R.id.btnScrollDown).setOnClickListener(v -> sendScroll(true));

        GestureDetector gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                tapDesktop(e.getX(), e.getY(), 1, 1);
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                tapDesktop(e.getX(), e.getY(), 1, 2);
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                tapDesktop(e.getX(), e.getY(), 3, 1);
            }
        });
        desktop.setOnTouchListener((v, event) -> gestures.onTouchEvent(event));

        current = store.selected();
        updateChrome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        refreshState();
        scheduleFrame(0);
        ui.postDelayed(stateLoop, 15000);
        ui.postDelayed(ticker, 1000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui.removeCallbacks(frameLoop);
        ui.removeCallbacks(stateLoop);
        ui.removeCallbacks(ticker);
    }

    // ------------------------------------------------------------ state -

    private final Runnable stateLoop = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            refreshState();
            ui.postDelayed(this, 15000);
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            updateStatusLine();
            updateOverlayButton();
            ui.postDelayed(this, 1000);
        }
    };

    private void refreshState() {
        if (current == null || stateInFlight) return;
        stateInFlight = true;
        final Store.Account acc = current;
        io.execute(() -> {
            try {
                String token = store.token(acc);
                JSONObject resp = Api.machines(token);
                JSONArray machines = resp.optJSONArray("machines");
                JSONObject machine = null;
                if (machines != null) {
                    for (int i = 0; i < machines.length(); i++) {
                        JSONObject m = machines.getJSONObject(i);
                        if (acc.machineId.equals(m.optString("id"))) machine = m;
                    }
                    if (machine == null && machines.length() > 0) machine = machines.getJSONObject(0);
                }
                final JSONObject found = machine;
                ui.post(() -> {
                    stateInFlight = false;
                    if (current == null || !acc.id.equals(current.id)) return;
                    if (found == null) {
                        machineState = "unknown";
                        statusText.setText("Tidak ada machine di akun ini");
                        return;
                    }
                    machineState = found.optString("state", "");
                    cooldownUntilMs = parseIso(found.optString("cooldownUntil", ""));
                    runStartedMs = parseIso(found.optString("runStartedAt", ""));
                    maxRunMinutes = found.optInt("maxRunMinutes", 0);
                    String name = found.optString("name", "");
                    if (!name.isEmpty()) current.machineName = name;
                    updateChrome();
                    if (isRunning()) scheduleFrame(0);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    stateInFlight = false;
                    if (current != null && acc.id.equals(current.id)) {
                        statusText.setText(friendlyError(e));
                    }
                });
            }
        });
    }

    private boolean isRunning() {
        return "running".equals(machineState);
    }

    // ------------------------------------------------------------ frames -

    private final Runnable frameLoop = new Runnable() {
        @Override
        public void run() {
            if (!resumed || current == null || !isRunning()) return;
            fetchFrame();
        }
    };

    private void scheduleFrame(long delayMs) {
        ui.removeCallbacks(frameLoop);
        if (resumed) ui.postDelayed(frameLoop, delayMs);
    }

    private void fetchFrame() {
        if (current == null || !isRunning()) return;
        if (frameInFlight) {
            scheduleFrame(600);
            return;
        }
        frameInFlight = true;
        final Store.Account acc = current;
        io.execute(() -> {
            try {
                byte[] jpg = Api.screenshot(store.token(acc), acc.machineId);
                Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                ui.post(() -> {
                    frameInFlight = false;
                    if (current != null && acc.id.equals(current.id) && bmp != null) {
                        Bitmap old = lastFrame;
                        lastFrame = bmp;
                        desktop.setImageBitmap(bmp);
                        if (old != null && old != bmp) old.recycle();
                        overlay.setVisibility(View.GONE);
                    }
                    scheduleFrame(1200);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    frameInFlight = false;
                    if (current != null && acc.id.equals(current.id)) {
                        if (String.valueOf(e.getMessage()).contains("machine_not_running")) {
                            refreshState();
                        } else {
                            statusText.setText(friendlyError(e));
                        }
                    }
                    scheduleFrame(3000);
                });
            }
        });
    }

    // ------------------------------------------------------------ control -

    private void tapDesktop(float viewX, float viewY, int button, int repeat) {
        if (current == null || !isRunning()) return;
        int[] xy = mapTap(viewX, viewY);
        if (xy == null) return;
        final Store.Account acc = current;
        io.execute(() -> {
            try {
                Api.click(store.token(acc), acc.machineId, xy[0], xy[1], button, repeat);
            } catch (Exception e) {
                ui.post(() -> statusText.setText(friendlyError(e)));
            }
            ui.postDelayed(this::fetchFrame, 300);
        });
    }

    private int[] mapTap(float viewX, float viewY) {
        int vw = desktop.getWidth();
        int vh = desktop.getHeight();
        if (vw == 0 || vh == 0) return null;
        float scale = Math.min(vw / (float) DESKTOP_W, vh / (float) DESKTOP_H);
        float dw = DESKTOP_W * scale;
        float dh = DESKTOP_H * scale;
        float ox = (vw - dw) / 2f;
        float oy = (vh - dh) / 2f;
        float x = (viewX - ox) / scale;
        float y = (viewY - oy) / scale;
        if (x < 0 || y < 0 || x > DESKTOP_W || y > DESKTOP_H) return null;
        return new int[]{(int) x, (int) y};
    }

    private void sendTypedText() {
        if (current == null || !isRunning()) {
            toast("Desktop belum jalan");
            return;
        }
        String text = inputText.getText().toString();
        if (text.isEmpty()) return;
        inputText.setText("");
        final Store.Account acc = current;
        io.execute(() -> {
            try {
                Api.typeText(store.token(acc), acc.machineId, text);
            } catch (Exception e) {
                ui.post(() -> statusText.setText(friendlyError(e)));
            }
            ui.postDelayed(this::fetchFrame, 300);
        });
    }

    private void sendKey(String keysym) {
        if (current == null || !isRunning()) {
            toast("Desktop belum jalan");
            return;
        }
        final Store.Account acc = current;
        io.execute(() -> {
            try {
                Api.key(store.token(acc), acc.machineId, keysym);
            } catch (Exception e) {
                ui.post(() -> statusText.setText(friendlyError(e)));
            }
            ui.postDelayed(this::fetchFrame, 300);
        });
    }

    private void sendScroll(boolean down) {
        if (current == null || !isRunning()) {
            toast("Desktop belum jalan");
            return;
        }
        final Store.Account acc = current;
        io.execute(() -> {
            try {
                Api.scroll(store.token(acc), acc.machineId, DESKTOP_W / 2, DESKTOP_H / 2, down);
            } catch (Exception e) {
                ui.post(() -> statusText.setText(friendlyError(e)));
            }
            ui.postDelayed(this::fetchFrame, 300);
        });
    }

    private void resumeMachine() {
        if (current == null) return;
        btnOverlayAction.setEnabled(false);
        btnOverlayAction.setText("Membangunkan…");
        final Store.Account acc = current;
        io.execute(() -> {
            try {
                Api.resume(store.token(acc), acc.machineId);
                ui.post(() -> {
                    toast("Resume dikirim, menunggu desktop jalan…");
                    refreshState();
                    ui.postDelayed(this::refreshState, 4000);
                    ui.postDelayed(this::refreshState, 10000);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    statusText.setText(friendlyError(e));
                    refreshState();
                });
            }
        });
    }

    // ------------------------------------------------------------ accounts UI -

    private void showAddAccount() {
        EditText input = new EditText(this);
        input.setHint("Tempel token API key InstaBox");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad, pad, pad);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Tambah Akun InstaBox")
                .setMessage("Token diambil dari dashboard InstaBox → API keys. "
                        + "Token disimpan terenkripsi di HP ini saja.")
                .setView(input)
                .setPositiveButton("Simpan", null)
                .setNegativeButton("Batal", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String token = input.getText().toString().trim();
                    if (token.isEmpty()) {
                        toast("Token kosong");
                        return;
                    }
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText("Memeriksa…");
                    validateAndSave(token, dialog);
                }));
        dialog.show();
    }

    private void validateAndSave(String token, AlertDialog dialog) {
        io.execute(() -> {
            try {
                JSONObject resp = Api.machines(token);
                JSONArray machines = resp.optJSONArray("machines");
                if (machines == null || machines.length() == 0) {
                    throw new Exception("Token valid, tapi akun ini tidak punya machine");
                }
                JSONObject machine = machines.getJSONObject(0);
                String machineId = machine.optString("id");
                String machineName = machine.optString("name");
                String email = "";
                try {
                    JSONObject me = Api.me(token);
                    email = me.optString("email", "");
                    if (email.isEmpty() && me.has("user")) email = me.getJSONObject("user").optString("email", "");
                    if (email.isEmpty() && me.has("account")) email = me.getJSONObject("account").optString("email", "");
                } catch (Exception ignored) {
                    // Email is a label nicety; machines already proved the token.
                }
                final String fEmail = email;
                ui.post(() -> {
                    for (Store.Account a : store.list()) {
                        if (a.machineId.equals(machineId)) {
                            store.setSelected(a.id);
                            current = store.selected();
                            machineState = "";
                            dialog.dismiss();
                            toast("Akun ini sudah tersimpan: " + a.displayName());
                            updateChrome();
                            refreshState();
                            return;
                        }
                    }
                    try {
                        current = store.add(machineName, fEmail, machineId, machineName, token);
                    } catch (Exception e) {
                        toast("Gagal menyimpan: " + e.getMessage());
                        return;
                    }
                    machineState = "";
                    dialog.dismiss();
                    toast("Akun tersimpan: " + current.displayName());
                    updateChrome();
                    refreshState();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText("Simpan");
                    toast(friendlyError(e));
                });
            }
        });
    }

    private void showAccountList() {
        List<Store.Account> accounts = store.list();
        if (accounts.isEmpty()) {
            showAddAccount();
            return;
        }
        String[] items = new String[accounts.size()];
        for (int i = 0; i < accounts.size(); i++) {
            Store.Account a = accounts.get(i);
            String mark = current != null && a.id.equals(current.id) ? "● " : "○ ";
            items[i] = mark + a.displayName()
                    + (a.email != null && !a.email.isEmpty() ? "\n" + a.email : "")
                    + "\nToken " + store.maskedToken(a);
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Pilih Akun (tahan lama untuk opsi)")
                .setItems(items, (d, which) -> {
                    Store.Account picked = accounts.get(which);
                    store.setSelected(picked.id);
                    current = store.selected();
                    machineState = "";
                    cooldownUntilMs = 0;
                    desktop.setImageBitmap(null);
                    updateChrome();
                    refreshState();
                })
                .setNegativeButton("Tutup", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getListView().setOnItemLongClickListener((parent, view, pos, id) -> {
            dialog.dismiss();
            showAccountOptions(accounts.get(pos));
            return true;
        }));
        dialog.show();
    }

    private void showAccountOptions(Store.Account account) {
        new AlertDialog.Builder(this)
                .setTitle(account.displayName())
                .setItems(new String[]{"Ganti nama", "Hapus akun dari aplikasi"}, (d, which) -> {
                    if (which == 0) showRename(account);
                    else confirmDelete(account);
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void showRename(Store.Account account) {
        EditText input = new EditText(this);
        input.setText(account.displayName());
        input.setSelection(input.getText().length());
        new AlertDialog.Builder(this)
                .setTitle("Ganti Nama Akun")
                .setView(input)
                .setPositiveButton("Simpan", (d, which) -> {
                    store.rename(account.id, input.getText().toString().trim());
                    current = store.selected();
                    updateChrome();
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void confirmDelete(Store.Account account) {
        new AlertDialog.Builder(this)
                .setTitle("Hapus " + account.displayName() + "?")
                .setMessage("Hanya token tersimpan di HP ini yang dihapus. "
                        + "Machine dan akun InstaBox-nya tidak disentuh.")
                .setPositiveButton("Hapus", (d, which) -> {
                    store.remove(account.id);
                    current = store.selected();
                    machineState = "";
                    desktop.setImageBitmap(null);
                    updateChrome();
                    refreshState();
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    // ------------------------------------------------------------ chrome -

    private void updateChrome() {
        if (current == null) {
            btnAccount.setText("Pilih akun ▾");
            overlay.setVisibility(View.VISIBLE);
            overlayTitle.setText("Belum ada akun");
            overlayMsg.setText("Tambah akun InstaBox dengan menempel token API key "
                    + "dari dashboard InstaBox. Menu utama aplikasi ini adalah "
                    + "tampilan desktop akun yang dipilih.");
            btnOverlayAction.setText("Tambah Akun");
            btnOverlayAction.setEnabled(true);
            statusText.setText("");
            return;
        }
        btnAccount.setText((isRunning() ? "● " : "○ ") + current.displayName() + " ▾");
        if (isRunning()) {
            if (lastFrame != null) overlay.setVisibility(View.GONE);
            else {
                overlay.setVisibility(View.VISIBLE);
                overlayTitle.setText(current.displayName());
                overlayMsg.setText("Desktop jalan, mengambil tampilan…");
                btnOverlayAction.setText("Muat Ulang");
                btnOverlayAction.setEnabled(true);
            }
        } else {
            overlay.setVisibility(View.VISIBLE);
            overlayTitle.setText(current.displayName() + " lagi tidur");
            overlayMsg.setText(machineState.isEmpty()
                    ? "Memeriksa status…"
                    : "Status: " + machineState + cooldownText());
            updateOverlayButton();
        }
        updateStatusLine();
    }

    private void updateOverlayButton() {
        if (current == null || isRunning()) return;
        long left = cooldownUntilMs - System.currentTimeMillis();
        if (left > 0) {
            btnOverlayAction.setEnabled(false);
            btnOverlayAction.setText("Cooldown " + formatDuration(left));
        } else {
            btnOverlayAction.setEnabled(true);
            btnOverlayAction.setText("Resume Desktop");
        }
    }

    private String cooldownText() {
        long left = cooldownUntilMs - System.currentTimeMillis();
        if (left <= 0) return "";
        return "\nCooldown selesai dalam " + formatDuration(left) + ".";
    }

    private void updateStatusLine() {
        if (current == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(isRunning() ? "● " : "○ ").append(current.displayName());
        if (isRunning()) {
            sb.append(" — jalan");
            if (runStartedMs > 0 && maxRunMinutes > 0) {
                long end = runStartedMs + maxRunMinutes * 60000L;
                long left = end - System.currentTimeMillis();
                if (left > 0) sb.append(" • sisa maks ").append(formatDuration(left));
            }
            sb.append(" • ketuk desktop untuk klik, tahan untuk klik kanan");
        } else if (!machineState.isEmpty()) {
            sb.append(" — ").append(machineState);
            long left = cooldownUntilMs - System.currentTimeMillis();
            if (left > 0) sb.append(" • cooldown ").append(formatDuration(left));
        } else {
            sb.append(" — memeriksa status…");
        }
        statusText.setText(sb.toString());
        btnAccount.setText((isRunning() ? "● " : "○ ") + current.displayName() + " ▾");
    }

    // ------------------------------------------------------------ helpers -

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private String friendlyError(Exception e) {
        if (e instanceof Api.ApiException) {
            Api.ApiException ae = (Api.ApiException) e;
            String body = ae.body == null ? "" : ae.body;
            if (ae.status == 401 || ae.status == 403) return "Token ditolak InstaBox (HTTP " + ae.status + ")";
            if (body.contains("machine_not_running")) return "Machine lagi tidur, resume dulu";
            if (body.contains("no_capacity")) return "Server InstaBox penuh, coba lagi sebentar";
            if (body.contains("operation_conflict")) return "Ada operasi lain berjalan, tunggu sebentar";
            return "InstaBox error HTTP " + ae.status;
        }
        String msg = e.getMessage();
        if (msg != null && (msg.contains("Unable to resolve host") || msg.contains("timeout")
                || msg.contains("Failed to connect"))) {
            return "Tidak bisa menjangkau api.instabox.sh, cek internet";
        }
        return msg == null ? "Terjadi kesalahan" : msg;
    }

    private static long parseIso(String iso) {
        if (iso == null || iso.isEmpty() || "null".equals(iso)) return 0;
        try {
            String norm = iso.replaceAll("\\.(\\d{3})\\d*Z$", ".$1Z");
            SimpleDateFormat fmt = norm.contains(".")
                    ? new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                    : new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = fmt.parse(norm);
            return d != null ? d.getTime() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static String formatDuration(long ms) {
        long sec = Math.max(0, ms / 1000);
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        if (h > 0) return h + "j " + m + "m";
        if (m > 0) return m + "m " + s + "d";
        return s + "d";
    }
}
