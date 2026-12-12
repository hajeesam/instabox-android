package com.hajeesam.instaboxdesktop;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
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
 * Main screen = the selected account's live desktop, with a noVNC-style
 * control bar on the left edge: account, drag/pan, keyboard, extra keys,
 * clipboard, fullscreen, settings, disconnect. Frames are screenshots
 * taken inside the box (see Api); control goes through xdotool.
 * Pinch to zoom, drag to pan when zoomed or in drag mode.
 */
public class MainActivity extends Activity {
    // Fallback only before the first frame arrives. Real desktop size
    // varies per box (1920x1080 landscape, 800x1512 portrait, ...) and
    // is taken from the screenshot bitmap: bitmap pixels ARE desktop
    // pixels. Hardcoding 1920x1080 sent taps off-screen on portrait
    // boxes — the "cannot click at all" bug.
    private static final int FALLBACK_W = 1920;
    private static final int FALLBACK_H = 1080;

    private Store store;
    private SharedPreferences settings;
    // Separate queues so a click never waits behind a screenshot fetch.
    private final ExecutorService frameIo = Executors.newSingleThreadExecutor();
    private final ExecutorService controlIo = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private View tapIndicator;

    private ImageView desktop;
    private LinearLayout overlay;
    private TextView overlayTitle;
    private TextView overlayMsg;
    private Button btnOverlayAction;
    private TextView statusChip;
    private ImageButton btnPan;
    private ImageButton btnKeyboard;
    private ImageButton btnExtra;
    private ImageButton btnClipboard;
    private ImageButton btnFullscreen;
    private ImageButton btnDisconnect;
    private LinearLayout panelKeyboard;
    private LinearLayout panelExtra;
    private LinearLayout panelClipboard;
    private EditText inputText;
    private EditText clipText;
    private Button btnCtrl;
    private Button btnAlt;

    private Store.Account current;
    private String machineState = "";
    private long cooldownUntilMs = 0;
    private long runStartedMs = 0;
    private int maxRunMinutes = 0;
    private boolean resumed = false;
    private boolean connected = true;
    private boolean frameInFlight = false;
    private boolean stateInFlight = false;
    private Bitmap lastFrame = null;

    private boolean panMode = false;
    private boolean fullscreen = false;
    private boolean modCtrl = false;
    private boolean modAlt = false;
    private LinearLayout openPanel = null;

    private final Matrix matrix = new Matrix();
    private float fitScale = 1f;
    private boolean zoomed = false;

    private int intervalMs = 900;
    private int quality = 55;
    private boolean useVnc = true;
    private RfbClient rfb;
    private volatile boolean vncActive;
    private long vncRetryAfterMs;
    private String lastBoxClipboard;
    private long lastInvalidateMs;
    private String vncFailReason;
    private boolean vncPointerDown;
    private int vncPointerX;
    private int vncPointerY;
    private long lastPingMs;
    private int pendingDirtyL = Integer.MAX_VALUE;
    private int pendingDirtyT = Integer.MAX_VALUE;
    private int pendingDirtyR;
    private int pendingDirtyB;
    private long lastUpdateCount;
    private int vncFps;
    private android.widget.ImageView cursorView;
    private Bitmap cursorBitmap;
    private int cursorHotX;
    private int cursorHotY;
    private boolean pointerKnown;
    private boolean keepAwake = true;

    // ------------------------------------------------------------ lifecycle -

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        store = new Store(this);
        settings = getSharedPreferences("settings", MODE_PRIVATE);
        intervalMs = settings.getInt("intervalMs", 900);
        quality = settings.getInt("quality", 55);
        // Migrate old slow defaults (v1.2.x) to the faster pipeline.
        if (intervalMs == 1200) intervalMs = 900;
        if (quality == 70) quality = 55;
        useVnc = settings.getBoolean("useVnc", true);
        keepAwake = settings.getBoolean("keepAwake", true);

        desktop = findViewById(R.id.desktop);
        overlay = findViewById(R.id.overlay);
        overlayTitle = findViewById(R.id.overlayTitle);
        overlayMsg = findViewById(R.id.overlayMsg);
        btnOverlayAction = findViewById(R.id.btnOverlayAction);
        statusChip = findViewById(R.id.statusChip);
        btnPan = findViewById(R.id.btnPan);
        btnKeyboard = findViewById(R.id.btnKeyboard);
        btnExtra = findViewById(R.id.btnExtra);
        btnClipboard = findViewById(R.id.btnClipboard);
        btnFullscreen = findViewById(R.id.btnFullscreen);
        btnDisconnect = findViewById(R.id.btnDisconnect);
        panelKeyboard = findViewById(R.id.panelKeyboard);
        panelExtra = findViewById(R.id.panelExtra);
        panelClipboard = findViewById(R.id.panelClipboard);
        inputText = findViewById(R.id.inputText);
        clipText = findViewById(R.id.clipText);

        findViewById(R.id.btnAccount).setOnClickListener(v -> showAccountList());
        View toolbar = findViewById(R.id.toolbar);
        TextView handle = findViewById(R.id.toolbarHandle);
        handle.setOnClickListener(v -> {
            boolean show = toolbar.getVisibility() != View.VISIBLE;
            toolbar.setVisibility(show ? View.VISIBLE : View.GONE);
            handle.setText(show ? "‹" : "›");
        });
        btnPan.setOnClickListener(v -> {
            panMode = !panMode;
            setBtnActive(btnPan, panMode);
            toast(panMode ? "Mode geser aktif: seret untuk menggeser tampilan. Ketuk tetap klik."
                    : "Mode geser mati");
        });
        btnPan.setOnLongClickListener(v -> {
            resetZoom();
            toast("Zoom direset");
            return true;
        });
        btnKeyboard.setOnClickListener(v -> togglePanel(panelKeyboard, btnKeyboard));
        btnExtra.setOnClickListener(v -> togglePanel(panelExtra, btnExtra));
        btnClipboard.setOnClickListener(v -> togglePanel(panelClipboard, btnClipboard));
        btnFullscreen.setOnClickListener(v -> setFullscreen(!fullscreen));
        findViewById(R.id.btnSettings).setOnClickListener(v -> showSettings());
        btnDisconnect.setOnClickListener(v -> setConnected(!connected));
        btnOverlayAction.setOnClickListener(v -> {
            if (current == null) showAddAccount();
            else if (!connected) setConnected(true);
            else resumeMachine();
        });
        statusChip.setOnClickListener(v -> {
            refreshState();
            scheduleFrame(0);
        });

        findViewById(R.id.btnSend).setOnClickListener(v -> sendTypedText());
        findViewById(R.id.btnEnter).setOnClickListener(v -> sendKey("Return"));
        inputText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedText();
                return true;
            }
            return false;
        });
        findViewById(R.id.btnClipPaste).setOnClickListener(v -> pasteFromPhone());
        findViewById(R.id.btnClipType).setOnClickListener(v -> typeClipboardText());
        findViewById(R.id.btnClipClear).setOnClickListener(v -> clipText.setText(""));
        findViewById(R.id.btnClipGet).setOnClickListener(v -> {
            if (lastBoxClipboard == null) {
                toast("Belum ada clipboard dari desktop. Copy teks di desktop saat mode VNC aktif.");
            } else {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("instabox", lastBoxClipboard));
                clipText.setText(lastBoxClipboard);
                toast("Clipboard desktop tersalin ke HP");
            }
        });

        buildExtraKeys();
        setupTouch();

        // Tap feedback ring, shown where the finger landed.
        tapIndicator = new View(this);
        tapIndicator.setBackgroundResource(R.drawable.bg_tap);
        tapIndicator.setVisibility(View.GONE);
        int size = (int) (40 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout.LayoutParams lp =
                new android.widget.FrameLayout.LayoutParams(size, size);
        tapIndicator.setLayoutParams(lp);
        ((android.widget.FrameLayout) desktop.getParent()).addView(tapIndicator);

        // Local cursor overlay: moves with the finger instantly, like
        // noVNC, instead of waiting for a server framebuffer round trip.
        cursorView = new android.widget.ImageView(this);
        cursorView.setVisibility(View.GONE);
        ((android.widget.FrameLayout) desktop.getParent()).addView(cursorView, 1);

        desktop.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if (!zoomed) fitMatrix();
        });

        current = store.selected();
        updateChrome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        applyKeepAwake();
        if (rfb != null) rfb.setPaused(false);
        refreshState();
        scheduleFrame(0);
        ui.postDelayed(stateLoop, 15000);
        ui.postDelayed(ticker, 1000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (rfb != null) rfb.setPaused(true);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui.removeCallbacks(frameLoop);
        ui.removeCallbacks(stateLoop);
        ui.removeCallbacks(ticker);
    }

    private void applyKeepAwake() {
        if (keepAwake) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ------------------------------------------------------------ touch -

    // Forgiving custom tap handling: a tap counts even if the finger
    // drifts up to 28dp (GestureDetector cancels taps after ~8dp, which
    // made the desktop feel unclickable). Taps always click, in every
    // mode; drag pans when zoomed/in drag mode, otherwise drags the
    // mouse in the box (select text, move windows) like noVNC.
    private float downX, downY, lastX, lastY;
    private long downTime;
    private boolean multiTouch, panning, mouseDragging, longPressFired;
    private long lastMoveSentMs;
    private Runnable pendingSingleTap;
    private float pendingTapX, pendingTapY;
    private long pendingTapTime;

    private final Runnable longPressRunnable = () -> {
        if (multiTouch || panning || mouseDragging) return;
        longPressFired = true;
        showTapIndicator(downX, downY);
        if (vncPointerDown && rfb != null) {
            rfb.pointer(vncPointerX, vncPointerY, 0);
            rfb.pointer(vncPointerX, vncPointerY, 4);
            rfb.pointer(vncPointerX, vncPointerY, 0);
            vncPointerDown = false;
            clearModifiers();
            return;
        }
        tapDesktop(downX, downY, 3, 1);
    };

    private void setupTouch() {
        ScaleGestureDetector scaler = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        float s = currentScale();
                        float target = Math.max(fitScale * 0.95f,
                                Math.min(fitScale * 6f, s * d.getScaleFactor()));
                        float factor = target / s;
                        matrix.postScale(factor, factor, d.getFocusX(), d.getFocusY());
                        clampPan();
                        desktop.setImageMatrix(matrix);
                        zoomed = target > fitScale * 1.05f;
                        if (!zoomed) fitMatrix();
                        return true;
                    }
                });
        desktop.setOnTouchListener((v, event) -> {
            scaler.onTouchEvent(event);
            handleTouch(event);
            return true;
        });
    }

    private void handleTouch(MotionEvent e) {
        float density = getResources().getDisplayMetrics().density;
        float slop = 10 * density;
        float tapTolerance = 28 * density;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downTime = System.currentTimeMillis();
                multiTouch = false;
                panning = false;
                mouseDragging = false;
                longPressFired = false;
                if (vncActive && rfb != null && !panMode && !zoomed) {
                    int[] xy = mapTap(downX, downY);
                    if (xy != null) {
                        if (modCtrl) rfb.key(0xffe3, true);
                        if (modAlt) rfb.key(0xffe9, true);
                        rfb.pointer(xy[0], xy[1], 1);
                        vncPointerDown = true;
                        vncPointerX = xy[0];
                        vncPointerY = xy[1];
                        pointerKnown = true;
                        positionCursor();
                        showTapIndicator(downX, downY);
                    }
                }
                ui.postDelayed(longPressRunnable, 550);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                multiTouch = true;
                ui.removeCallbacks(longPressRunnable);
                cancelPendingTap();
                if (vncPointerDown && rfb != null) {
                    rfb.pointer(vncPointerX, vncPointerY, 0);
                    vncPointerDown = false;
                    clearModifiers();
                }
                if (mouseDragging) endMouseDrag(e.getX(), e.getY());
                break;
            case MotionEvent.ACTION_MOVE:
                if (multiTouch || e.getPointerCount() > 1) break;
                if (vncPointerDown && rfb != null) {
                    float d = (float) Math.hypot(e.getX() - downX, e.getY() - downY);
                    if (d > slop) ui.removeCallbacks(longPressRunnable);
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastMoveSentMs > 16) {
                        lastMoveSentMs = nowMs;
                        int[] xy = mapTapClamped(e.getX(), e.getY());
                        vncPointerX = xy[0];
                        vncPointerY = xy[1];
                        pointerKnown = true;
                        positionCursor();
                        rfb.pointer(xy[0], xy[1], 1);
                    }
                    lastX = e.getX();
                    lastY = e.getY();
                    break;
                }
                float dx = e.getX() - lastX;
                float dy = e.getY() - lastY;
                float dist = (float) Math.hypot(e.getX() - downX, e.getY() - downY);
                if (dist > slop) ui.removeCallbacks(longPressRunnable);
                if (panMode || zoomed) {
                    if (dist > slop) {
                        panning = true;
                        matrix.postTranslate(dx, dy);
                        clampPan();
                        desktop.setImageMatrix(matrix);
                        positionCursor();
                    }
                } else if (isRunning()) {
                    if (!mouseDragging && dist > slop) {
                        int[] start = mapTap(downX, downY);
                        if (start != null) {
                            mouseDragging = true;
                            sendMouseDown(start[0], start[1]);
                        }
                    }
                    if (mouseDragging) {
                        long now = System.currentTimeMillis();
                        if (now - lastMoveSentMs > (vncActive ? 40 : 150)) {
                            lastMoveSentMs = now;
                            int[] xy = mapTap(e.getX(), e.getY());
                            if (xy != null) sendMouseMove(xy[0], xy[1]);
                        }
                    }
                }
                lastX = e.getX();
                lastY = e.getY();
                break;
            case MotionEvent.ACTION_UP:
                ui.removeCallbacks(longPressRunnable);
                if (vncPointerDown && rfb != null) {
                    int[] xy = mapTapClamped(e.getX(), e.getY());
                    rfb.pointer(xy[0], xy[1], 0);
                    if (modAlt) rfb.key(0xffe9, false);
                    if (modCtrl) rfb.key(0xffe3, false);
                    clearModifiers();
                    vncPointerDown = false;
                    break;
                }
                if (multiTouch) {
                    multiTouch = false;
                    break;
                }
                if (mouseDragging) {
                    endMouseDrag(e.getX(), e.getY());
                    break;
                }
                if (panning) {
                    panning = false;
                    break;
                }
                if (longPressFired) break;
                long duration = System.currentTimeMillis() - downTime;
                float upDist = (float) Math.hypot(e.getX() - downX, e.getY() - downY);
                if (duration <= 600 && upDist <= tapTolerance) {
                    onTap(e.getX(), e.getY());
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                ui.removeCallbacks(longPressRunnable);
                cancelPendingTap();
                if (vncPointerDown && rfb != null) {
                    rfb.pointer(vncPointerX, vncPointerY, 0);
                    vncPointerDown = false;
                    clearModifiers();
                }
                if (mouseDragging) endMouseDrag(e.getX(), e.getY());
                panning = false;
                multiTouch = false;
                break;
        }
    }

    private void onTap(float x, float y) {
        showTapIndicator(x, y);
        if (vncActive) {
            // No double-tap delay in VNC mode: two taps are two clicks,
            // the box itself decides it was a double click.
            tapDesktop(x, y, 1, 1);
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        long now = System.currentTimeMillis();
        if (pendingSingleTap != null && now - pendingTapTime <= 400
                && Math.hypot(x - pendingTapX, y - pendingTapY) <= 40 * density) {
            cancelPendingTap();
            tapDesktop(x, y, 1, 2);
            return;
        }
        pendingTapX = x;
        pendingTapY = y;
        pendingTapTime = now;
        pendingSingleTap = () -> {
            pendingSingleTap = null;
            tapDesktop(x, y, 1, 1);
        };
        ui.postDelayed(pendingSingleTap, 200);
    }

    private void cancelPendingTap() {
        if (pendingSingleTap != null) {
            ui.removeCallbacks(pendingSingleTap);
            pendingSingleTap = null;
        }
    }

    private void sendMouseDown(int x, int y) {
        if (vncActive && rfb != null) {
            rfb.pointer(x, y, 1);
            return;
        }
        if (current == null) return;
        final Store.Account acc = current;
        controlIo.execute(() -> {
            try {
                Api.mouseDown(store.token(acc), acc.machineId, x, y, 1);
            } catch (Exception e) {
                ui.post(() -> statusChip.setText(friendlyError(e)));
            }
        });
    }

    private void sendMouseMove(int x, int y) {
        if (vncActive && rfb != null) {
            rfb.pointer(x, y, 1);
            return;
        }
        if (current == null) return;
        final Store.Account acc = current;
        controlIo.execute(() -> {
            try {
                Api.mouseMove(store.token(acc), acc.machineId, x, y);
            } catch (Exception ignored) {
            }
        });
    }

    private void endMouseDrag(float viewX, float viewY) {
        mouseDragging = false;
        if (current == null) return;
        int[] xy = mapTapClamped(viewX, viewY);
        if (vncActive && rfb != null) {
            rfb.pointer(xy[0], xy[1], 0);
            return;
        }
        final Store.Account acc = current;
        final int q = quality;
        controlIo.execute(() -> {
            try {
                byte[] jpg = Api.mouseUp(store.token(acc), acc.machineId, xy[0], xy[1], 1, q);
                ui.post(() -> {
                    showFrame(jpg, acc);
                    scheduleFrame(intervalMs);
                });
            } catch (Exception e) {
                ui.post(() -> statusChip.setText(friendlyError(e)));
            }
        });
    }

    private int[] mapTapClamped(float viewX, float viewY) {
        Matrix inv = new Matrix();
        int bw = lastFrame != null ? lastFrame.getWidth() : FALLBACK_W;
        int bh = lastFrame != null ? lastFrame.getHeight() : FALLBACK_H;
        if (!matrix.invert(inv)) return new int[]{FALLBACK_W / 2, FALLBACK_H / 2};
        float[] pts = {viewX, viewY};
        inv.mapPoints(pts);
        float cx = Math.max(0, Math.min(bw, pts[0]));
        float cy = Math.max(0, Math.min(bh, pts[1]));
        // Bitmap pixels are desktop pixels, whatever the box resolution.
        return new int[]{(int) cx, (int) cy};
    }

    private float currentScale() {
        float[] v = new float[9];
        matrix.getValues(v);
        return v[Matrix.MSCALE_X];
    }

    private void fitMatrix() {
        int vw = desktop.getWidth();
        int vh = desktop.getHeight();
        if (vw == 0 || vh == 0) return;
        int bw = lastFrame != null ? lastFrame.getWidth() : FALLBACK_W;
        int bh = lastFrame != null ? lastFrame.getHeight() : FALLBACK_H;
        fitScale = Math.min(vw / (float) bw, vh / (float) bh);
        matrix.reset();
        matrix.postScale(fitScale, fitScale);
        matrix.postTranslate((vw - bw * fitScale) / 2f, (vh - bh * fitScale) / 2f);
        desktop.setImageMatrix(matrix);
        zoomed = false;
        positionCursor();
    }

    private void resetZoom() {
        zoomed = false;
        fitMatrix();
    }

    private void clampPan() {
        int vw = desktop.getWidth();
        int vh = desktop.getHeight();
        int bw = lastFrame != null ? lastFrame.getWidth() : FALLBACK_W;
        int bh = lastFrame != null ? lastFrame.getHeight() : FALLBACK_H;
        float s = currentScale();
        float[] v = new float[9];
        matrix.getValues(v);
        float tx = v[Matrix.MTRANS_X];
        float ty = v[Matrix.MTRANS_Y];
        float dw = bw * s;
        float dh = bh * s;
        float margin = 120f;
        float clampedX = Math.max(vw - dw - margin, Math.min(margin, tx));
        float clampedY = Math.max(vh - dh - margin, Math.min(margin, ty));
        if (clampedX != tx || clampedY != ty) {
            matrix.postTranslate(clampedX - tx, clampedY - ty);
        }
    }

    private int[] mapTap(float viewX, float viewY) {
        Matrix inv = new Matrix();
        if (!matrix.invert(inv)) return null;
        float[] pts = {viewX, viewY};
        inv.mapPoints(pts);
        int bw = lastFrame != null ? lastFrame.getWidth() : FALLBACK_W;
        int bh = lastFrame != null ? lastFrame.getHeight() : FALLBACK_H;
        if (pts[0] < 0 || pts[1] < 0 || pts[0] > bw || pts[1] > bh) return null;
        // Bitmap pixels are desktop pixels, whatever the box resolution.
        return new int[]{(int) pts[0], (int) pts[1]};
    }

    // ------------------------------------------------------------ panels -

    private void togglePanel(LinearLayout panel, ImageButton btn) {
        boolean opening = openPanel != panel;
        panelKeyboard.setVisibility(View.GONE);
        panelExtra.setVisibility(View.GONE);
        panelClipboard.setVisibility(View.GONE);
        setBtnActive(btnKeyboard, false);
        setBtnActive(btnExtra, false);
        setBtnActive(btnClipboard, false);
        openPanel = null;
        if (opening) {
            panel.setVisibility(View.VISIBLE);
            setBtnActive(btn, true);
            openPanel = panel;
            if (panel == panelKeyboard) {
                inputText.requestFocus();
                showSoftKeyboard(inputText);
            } else if (panel == panelClipboard) {
                clipText.requestFocus();
            }
        } else {
            hideSoftKeyboard();
        }
    }

    private void setBtnActive(ImageButton btn, boolean active) {
        btn.setBackgroundResource(active ? R.drawable.bg_accent : android.R.color.transparent);
    }

    private void showSoftKeyboard(View view) {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
    }

    private void hideSoftKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        View focus = getCurrentFocus();
        if (imm != null && focus != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    private void buildExtraKeys() {
        LinearLayout rows = findViewById(R.id.extraRows);
        String[][][] spec = {
                {{"Esc", "Escape"}, {"Tab", "Tab"}, {"Ctrl", "MOD_CTRL"}, {"Alt", "MOD_ALT"}, {"Del", "Delete"}, {"⌫", "BackSpace"}},
                {{"←", "Left"}, {"↑", "Up"}, {"↓", "Down"}, {"→", "Right"}, {"Home", "Home"}, {"End", "End"}},
                {{"PgUp", "Prior"}, {"PgDn", "Next"}, {"F1", "F1"}, {"F2", "F2"}, {"F3", "F3"}, {"F4", "F4"}},
                {{"F5", "F5"}, {"F6", "F6"}, {"F7", "F7"}, {"F8", "F8"}, {"F9", "F9"}, {"F10", "F10"}},
                {{"F11", "F11"}, {"F12", "F12"}, {"Ctrl+C", "ctrl+c"}, {"Ctrl+V", "ctrl+v"}, {"Ctrl+A", "ctrl+a"}, {"Ctrl+Z", "ctrl+z"}},
        };
        int dp = (int) getResources().getDisplayMetrics().density;
        for (String[][] row : spec) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lineParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lineParams.topMargin = 4 * dp;
            line.setLayoutParams(lineParams);
            for (String[] key : row) {
                Button b = new Button(this);
                b.setText(key[0]);
                b.setAllCaps(false);
                b.setTextColor(0xFFFFFFFF);
                b.setTextSize(13);
                b.setBackgroundResource(R.drawable.bg_button);
                b.setPadding(0, 6 * dp, 0, 6 * dp);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                p.setMarginStart(3 * dp);
                p.setMarginEnd(3 * dp);
                b.setLayoutParams(p);
                final String action = key[1];
                b.setOnClickListener(v -> onExtraKey(action, b));
                if ("MOD_CTRL".equals(action)) btnCtrl = b;
                if ("MOD_ALT".equals(action)) btnAlt = b;
                line.addView(b);
            }
            rows.addView(line);
        }
    }

    private void onExtraKey(String action, Button btn) {
        if ("MOD_CTRL".equals(action)) {
            modCtrl = !modCtrl;
            btn.setBackgroundResource(modCtrl ? R.drawable.bg_accent : R.drawable.bg_button);
            return;
        }
        if ("MOD_ALT".equals(action)) {
            modAlt = !modAlt;
            btn.setBackgroundResource(modAlt ? R.drawable.bg_accent : R.drawable.bg_button);
            return;
        }
        String keysym = action;
        if (!action.contains("+")) {
            if (modCtrl) keysym = "ctrl+" + keysym;
            if (modAlt) keysym = "alt+" + keysym;
        }
        clearModifiers();
        sendKey(keysym);
    }

    private void clearModifiers() {
        modCtrl = false;
        modAlt = false;
        if (btnCtrl != null) btnCtrl.setBackgroundResource(R.drawable.bg_button);
        if (btnAlt != null) btnAlt.setBackgroundResource(R.drawable.bg_button);
    }

    // ------------------------------------------------------------ fullscreen / disconnect -

    private void setFullscreen(boolean on) {
        fullscreen = on;
        setBtnActive(btnFullscreen, on);
        // Status chip stays visible in fullscreen: it is the only
        // account/state feedback and the manual refresh target.
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                if (on) {
                    c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(on
                    ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    : View.SYSTEM_UI_FLAG_VISIBLE);
        }
        ui.postDelayed(() -> {
            if (!zoomed) fitMatrix();
        }, 300);
    }

    private void setConnected(boolean on) {
        connected = on;
        setBtnActive(btnDisconnect, !on);
        if (on) {
            toast("Menyambungkan lagi…");
            refreshState();
            scheduleFrame(0);
        } else {
            stopVnc();
            ui.removeCallbacks(frameLoop);
            toast("Terputus. Ketuk ikon daya untuk menyambung lagi.");
        }
        updateChrome();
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
            if (rfb != null) {
                vncFps = (int) (rfb.updateCount - lastUpdateCount);
                lastUpdateCount = rfb.updateCount;
            }
            if (vncActive && rfb != null
                    && System.currentTimeMillis() - lastPingMs > 5000) {
                lastPingMs = System.currentTimeMillis();
                rfb.ping();
            }
            ui.postDelayed(this, 1000);
        }
    };

    private void refreshState() {
        if (current == null || !connected || stateInFlight) return;
        stateInFlight = true;
        final Store.Account acc = current;
        controlIo.execute(() -> {
            try {
                JSONObject resp = Api.machines(store.token(acc));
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
                        statusChip.setText("Tidak ada machine di akun ini");
                        return;
                    }
                    machineState = found.optString("state", "");
                    cooldownUntilMs = parseIso(found.optString("cooldownUntil", ""));
                    runStartedMs = parseIso(found.optString("runStartedAt", ""));
                    maxRunMinutes = found.optInt("maxRunMinutes", 0);
                    String name = found.optString("name", "");
                    if (!name.isEmpty()) current.machineName = name;
                    updateChrome();
                    if (isRunning()) {
                        maybeStartVnc();
                        scheduleFrame(0);
                    } else if (vncActive) {
                        stopVnc();
                    }
                });
            } catch (Exception e) {
                ui.post(() -> {
                    stateInFlight = false;
                    if (current != null && acc.id.equals(current.id)) {
                        statusChip.setText(friendlyError(e));
                    }
                });
            }
        });
    }

    private boolean isRunning() {
        return connected && "running".equals(machineState);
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

    /** Show a JPEG frame returned by screenshot or by an action. */
    private void showFrame(byte[] jpg, Store.Account acc) {
        if (vncActive) return;
        if (jpg == null || current == null || !acc.id.equals(current.id)) return;
        Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        if (bmp == null) return;
        boolean first = lastFrame == null;
        Bitmap old = lastFrame;
        lastFrame = bmp;
        desktop.setImageBitmap(bmp);
        if (old != null && old != bmp) old.recycle();
        if (first && !zoomed) fitMatrix();
        overlay.setVisibility(View.GONE);
    }

    private void fetchFrame() {
        if (vncActive) {
            scheduleFrame(2000);
            return;
        }
        if (current == null || !isRunning()) return;
        if (frameInFlight) {
            scheduleFrame(300);
            return;
        }
        frameInFlight = true;
        final Store.Account acc = current;
        final int q = quality;
        final long startMs = System.currentTimeMillis();
        frameIo.execute(() -> {
            try {
                byte[] jpg = Api.screenshot(store.token(acc), acc.machineId, q);
                ui.post(() -> {
                    frameInFlight = false;
                    showFrame(jpg, acc);
                    // Pipeline: interval is the target period, not a
                    // pause added after each fetch.
                    long elapsed = System.currentTimeMillis() - startMs;
                    scheduleFrame(Math.max(50, intervalMs - elapsed));
                });
            } catch (Exception e) {
                ui.post(() -> {
                    frameInFlight = false;
                    if (current != null && acc.id.equals(current.id)) {
                        if (String.valueOf(e.getMessage()).contains("machine_not_running")) {
                            refreshState();
                        } else {
                            statusChip.setText(friendlyError(e));
                        }
                    }
                    scheduleFrame(3000);
                });
            }
        });
    }

    // ------------------------------------------------------------ control -

    private void tapDesktop(float viewX, float viewY, int button, int repeat) {
        if (current == null || !isRunning()) {
            toast(current == null ? "Belum ada akun"
                    : !connected ? "Terputus — ketuk ikon daya untuk menyambung lagi"
                    : "Desktop belum jalan — tunggu atau ketuk Resume");
            return;
        }
        int[] xy = mapTap(viewX, viewY);
        if (xy == null) return;
        if (vncActive && rfb != null) {
            int mask = button == 3 ? 4 : 1;
            if (modCtrl) rfb.key(0xffe3, true);
            if (modAlt) rfb.key(0xffe9, true);
            for (int i = 0; i < repeat; i++) {
                rfb.pointer(xy[0], xy[1], mask);
                rfb.pointer(xy[0], xy[1], 0);
            }
            if (modAlt) rfb.key(0xffe9, false);
            if (modCtrl) rfb.key(0xffe3, false);
            clearModifiers();
            return;
        }
        final Store.Account acc = current;
        final boolean ctrl = modCtrl;
        final boolean alt = modAlt;
        clearModifiers();
        final int q = quality;
        controlIo.execute(() -> {
            try {
                // Frame showing the click effect returns in the same request.
                byte[] jpg = Api.click(store.token(acc), acc.machineId, xy[0], xy[1],
                        button, repeat, ctrl, alt, q);
                ui.post(() -> {
                    showFrame(jpg, acc);
                    scheduleFrame(intervalMs);
                });
            } catch (Exception e) {
                ui.post(() -> statusChip.setText(friendlyError(e)));
            }
        });
    }

    private void showTapIndicator(float x, float y) {
        if (tapIndicator == null) return;
        android.widget.FrameLayout.LayoutParams lp =
                (android.widget.FrameLayout.LayoutParams) tapIndicator.getLayoutParams();
        lp.leftMargin = (int) x - lp.width / 2;
        lp.topMargin = (int) y - lp.height / 2;
        tapIndicator.setLayoutParams(lp);
        tapIndicator.setAlpha(1f);
        tapIndicator.setScaleX(0.6f);
        tapIndicator.setScaleY(0.6f);
        tapIndicator.setVisibility(View.VISIBLE);
        tapIndicator.animate().alpha(0f).scaleX(1.3f).scaleY(1.3f).setDuration(450)
                .withEndAction(() -> tapIndicator.setVisibility(View.GONE)).start();
    }

    private void sendTypedText() {
        if (!requireRunning()) return;
        String text = inputText.getText().toString();
        if (text.isEmpty()) return;
        inputText.setText("");
        typeIntoBox(text);
    }

    private void typeClipboardText() {
        if (!requireRunning()) return;
        String text = clipText.getText().toString();
        if (text.isEmpty()) {
            toast("Teks kosong");
            return;
        }
        toast("Mengetikkan " + text.length() + " karakter ke desktop…");
        typeIntoBox(text);
    }

    private void typeIntoBox(String text) {
        if (vncActive && rfb != null) {
            rfb.sendClipboard(text);
            rfb.typeText(text);
            return;
        }
        final Store.Account acc = current;
        final int q = quality;
        controlIo.execute(() -> {
            try {
                byte[] jpg = Api.typeText(store.token(acc), acc.machineId, text, q);
                ui.post(() -> {
                    showFrame(jpg, acc);
                    scheduleFrame(intervalMs);
                });
            } catch (Exception e) {
                ui.post(() -> statusChip.setText(friendlyError(e)));
            }
        });
    }

    private void pasteFromPhone() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip()) {
            ClipData clip = cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence text = clip.getItemAt(0).coerceToText(this);
                if (text != null) {
                    clipText.setText(text);
                    clipText.setSelection(clipText.getText().length());
                    return;
                }
            }
        }
        toast("Clipboard HP kosong");
    }

    private void sendKey(String keysym) {
        if (!requireRunning()) return;
        if (vncActive && rfb != null) {
            sendKeyVnc(keysym);
            return;
        }
        final Store.Account acc = current;
        final int q = quality;
        controlIo.execute(() -> {
            try {
                byte[] jpg = Api.key(store.token(acc), acc.machineId, keysym, q);
                ui.post(() -> {
                    showFrame(jpg, acc);
                    scheduleFrame(intervalMs);
                });
            } catch (Exception e) {
                ui.post(() -> statusChip.setText(friendlyError(e)));
            }
        });
    }

    private boolean requireRunning() {
        if (current == null || !isRunning()) {
            toast("Desktop belum jalan");
            return false;
        }
        return true;
    }

    private void resumeMachine() {
        if (current == null) return;
        btnOverlayAction.setEnabled(false);
        btnOverlayAction.setText("Membangunkan…");
        final Store.Account acc = current;
        controlIo.execute(() -> {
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
                    statusChip.setText(friendlyError(e));
                    refreshState();
                });
            }
        });
    }


    // ---------------------------------------------------------------- VNC -

    private void maybeStartVnc() {
        if (!useVnc || vncActive || rfb != null || current == null || !isRunning()) return;
        if (System.currentTimeMillis() < vncRetryAfterMs) return;
        final Store.Account acc = current;
        final RfbClient[] holder = new RfbClient[1];
        RfbClient client = new RfbClient(new RfbClient.Listener() {
            @Override
            public void onFramebuffer(Bitmap bitmap) {
                ui.post(() -> {
                    if (current == null || !acc.id.equals(current.id)) return;
                    lastFrame = bitmap;
                    desktop.setImageBitmap(bitmap);
                    if (!zoomed) fitMatrix();
                    overlay.setVisibility(View.GONE);
                    vncActive = true;
                    vncFailReason = null;
                    if (rfb != null) rfb.ping();
                    updateChrome();
                });
            }

            @Override
            public void onUpdate() {
                RfbClient c = rfb;
                if (c != null && c.dirtyR > c.dirtyL) {
                    synchronized (MainActivity.this) {
                        pendingDirtyL = Math.min(pendingDirtyL, c.dirtyL);
                        pendingDirtyT = Math.min(pendingDirtyT, c.dirtyT);
                        pendingDirtyR = Math.max(pendingDirtyR, c.dirtyR);
                        pendingDirtyB = Math.max(pendingDirtyB, c.dirtyB);
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastInvalidateMs < 16) {
                    ui.postDelayed(this::flushDirty, 16);
                    return;
                }
                lastInvalidateMs = now;
                ui.post(this::flushDirty);
            }

            private void flushDirty() {
                int l, t, r, b;
                synchronized (MainActivity.this) {
                    l = pendingDirtyL; t = pendingDirtyT;
                    r = pendingDirtyR; b = pendingDirtyB;
                    pendingDirtyL = Integer.MAX_VALUE;
                    pendingDirtyT = Integer.MAX_VALUE;
                    pendingDirtyR = 0;
                    pendingDirtyB = 0;
                }
                if (r <= l || b <= t) {
                    desktop.invalidate();
                    return;
                }
                float[] pts = {l, t, r, b};
                matrix.mapPoints(pts);
                desktop.invalidate(new android.graphics.Rect(
                        (int) pts[0] - 2, (int) pts[1] - 2,
                        (int) pts[2] + 2, (int) pts[3] + 2));
            }

            @Override
            public void onClipboard(String text) {
                lastBoxClipboard = text;
            }

            @Override
            public void onCursor(Bitmap bitmap, int hotspotX, int hotspotY) {
                ui.post(() -> {
                    cursorBitmap = bitmap;
                    cursorHotX = hotspotX;
                    cursorHotY = hotspotY;
                    cursorView.setImageBitmap(bitmap);
                    positionCursor();
                });
            }

            @Override
            public void onClosed(String reason) {
                ui.post(() -> {
                    if (rfb == holder[0]) rfb = null;
                    boolean wasActive = vncActive;
                    vncActive = false;
                    vncRetryAfterMs = System.currentTimeMillis() + 15000;
                    vncFailReason = reason;
                    if (wasActive && connected && current != null && acc.id.equals(current.id)) {
                        statusChip.setText(reason + " — mode screenshot");
                        refreshState();
                        scheduleFrame(0);
                    }
                    updateChrome();
                });
            }
        });
        holder[0] = client;
        rfb = client;
        new Thread(() -> {
            try {
                String token = store.token(acc);
                boolean ok = client.connect(token, acc.machineId);
                if (!ok && client.httpStatus == 409) {
                    // Desktop not started yet: start it, then retry once.
                    Api.desktopAction(token, acc.machineId, "start");
                    ok = client.connect(token, acc.machineId);
                }
                if (!ok) {
                    ui.post(() -> {
                        if (rfb == client) rfb = null;
                        vncRetryAfterMs = System.currentTimeMillis() + 15000;
                        vncFailReason = client.httpStatus == 401 || client.httpStatus == 403
                                ? "token butuh scope machines:write"
                                : "VNC gagal " + client.httpStatus;
                        statusChip.setText(vncFailReason + " — mode screenshot");
                        toast(vncFailReason + " — memakai mode screenshot (lambat)");
                        scheduleFrame(0);
                    });
                }
            } catch (Exception e) {
                ui.post(() -> {
                    if (rfb == client) rfb = null;
                    vncRetryAfterMs = System.currentTimeMillis() + 15000;
                    vncFailReason = "VNC gagal: " + friendlyError(e);
                    statusChip.setText(vncFailReason + " — mode screenshot");
                    scheduleFrame(0);
                });
            }
        }, "vnc-connect").start();
    }

    private void stopVnc() {
        if (rfb != null) {
            rfb.close();
            rfb = null;
        }
        vncActive = false;
        if (cursorView != null) cursorView.setVisibility(View.GONE);
    }

    private void positionCursor() {
        if (cursorView == null || cursorBitmap == null || !pointerKnown || !vncActive) {
            if (cursorView != null) cursorView.setVisibility(View.GONE);
            return;
        }
        float scale = currentScale();
        float[] pts = {vncPointerX, vncPointerY};
        matrix.mapPoints(pts);
        android.widget.FrameLayout.LayoutParams lp =
                new android.widget.FrameLayout.LayoutParams(
                        Math.max(1, (int) (cursorBitmap.getWidth() * scale)),
                        Math.max(1, (int) (cursorBitmap.getHeight() * scale)));
        lp.leftMargin = (int) (pts[0] - cursorHotX * scale);
        lp.topMargin = (int) (pts[1] - cursorHotY * scale);
        cursorView.setLayoutParams(lp);
        cursorView.setVisibility(View.VISIBLE);
    }

    private void sendKeyVnc(String keysym) {
        if (modCtrl) rfb.key(0xffe3, true);
        if (modAlt) rfb.key(0xffe9, true);
        if (keysym.startsWith("ctrl+")) {
            rfb.key(0xffe3, true);
            rfb.keyTap(keysym.charAt(5));
            rfb.key(0xffe3, false);
        } else {
            rfb.keyTap(keysymCode(keysym));
        }
        if (modAlt) rfb.key(0xffe9, false);
        if (modCtrl) rfb.key(0xffe3, false);
        clearModifiers();
    }

    private int keysymCode(String name) {
        switch (name) {
            case "Escape": return 0xff1b;
            case "Tab": return 0xff09;
            case "Return": return 0xff0d;
            case "BackSpace": return 0xff08;
            case "Delete": return 0xffff;
            case "Left": return 0xff51;
            case "Up": return 0xff52;
            case "Right": return 0xff53;
            case "Down": return 0xff54;
            case "Home": return 0xff50;
            case "End": return 0xff57;
            case "Prior": return 0xff55;
            case "Next": return 0xff56;
            default:
                if (name.startsWith("F") && name.length() <= 3) {
                    try {
                        int n = Integer.parseInt(name.substring(1));
                        if (n >= 1 && n <= 12) return 0xffbe + n - 1;
                    } catch (NumberFormatException ignored) {}
                }
                return name.isEmpty() ? 0 : name.charAt(0);
        }
    }

    // ------------------------------------------------------------ settings -

    private void showSettings() {
        int dp = (int) getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(20 * dp, 12 * dp, 20 * dp, 4 * dp);

        root.addView(label("Kecepatan refresh desktop"));
        RadioGroup intervalGroup = new RadioGroup(this);
        intervalGroup.setOrientation(RadioGroup.HORIZONTAL);
        int[] intervals = {400, 900, 1800};
        String[] intervalLabels = {"Cepat 0,4 dtk", "Normal 0,9 dtk", "Hemat 1,8 dtk"};
        for (int i = 0; i < intervals.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(intervalLabels[i]);
            rb.setId(intervals[i]);
            rb.setChecked(intervalMs == intervals[i]);
            intervalGroup.addView(rb);
        }
        root.addView(intervalGroup);

        root.addView(label("Kualitas gambar"));
        RadioGroup qualityGroup = new RadioGroup(this);
        qualityGroup.setOrientation(RadioGroup.HORIZONTAL);
        int[] qualities = {40, 55, 75};
        String[] qualityLabels = {"Hemat", "Normal", "Tajam"};
        for (int i = 0; i < qualities.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(qualityLabels[i]);
            rb.setId(qualities[i]);
            rb.setChecked(quality == qualities[i]);
            qualityGroup.addView(rb);
        }
        root.addView(qualityGroup);

        CheckBox vncBox = new CheckBox(this);
        vncBox.setText("Mode VNC cepat (disarankan) — matikan untuk mode screenshot");
        vncBox.setChecked(useVnc);
        root.addView(vncBox);

        CheckBox awakeBox = new CheckBox(this);
        awakeBox.setText("Layar HP tetap menyala saat aplikasi terbuka");
        awakeBox.setChecked(keepAwake);
        root.addView(awakeBox);

        TextView stats = new TextView(this);
        if (vncActive && rfb != null) {
            stats.setText("VNC aktif • RTT " + rfb.rttMs + " ms • " + vncFps
                    + " update/dtk • decode " + rfb.decodeMsAvg + " ms • update terakhir "
                    + (rfb.lastUpdateBytes / 1024) + " KB");
        } else if (useVnc) {
            stats.setText("Mode screenshot (VNC belum tersambung"
                    + (vncFailReason != null ? ": " + vncFailReason : "") + ")");
        } else {
            stats.setText("Mode screenshot (VNC dimatikan di pengaturan)");
        }
        stats.setPadding(0, 24, 0, 0);
        root.addView(stats);
        TextView about = label("InstaBox Desktop v1.6.0 — token tersimpan terenkripsi di HP ini, "
                + "desktop diambil sebagai screenshot berkala dari dalam box.");
        about.setTextSize(12);
        root.addView(about);

        new AlertDialog.Builder(this)
                .setTitle("Pengaturan")
                .setView(root)
                .setPositiveButton("Simpan", (d, which) -> {
                    int selInterval = intervalGroup.getCheckedRadioButtonId();
                    if (selInterval > 0) intervalMs = selInterval;
                    int selQuality = qualityGroup.getCheckedRadioButtonId();
                    if (selQuality > 0) quality = selQuality;
                    keepAwake = awakeBox.isChecked();
                    boolean newUseVnc = vncBox.isChecked();
                    if (newUseVnc != useVnc) {
                        useVnc = newUseVnc;
                        vncRetryAfterMs = 0;
                        if (useVnc) {
                            maybeStartVnc();
                        } else {
                            stopVnc();
                            scheduleFrame(0);
                        }
                    }
                    settings.edit()
                            .putInt("intervalMs", intervalMs)
                            .putInt("quality", quality)
                            .putBoolean("keepAwake", keepAwake)
                            .putBoolean("useVnc", useVnc)
                            .apply();
                    applyKeepAwake();
                    scheduleFrame(0);
                    toast("Pengaturan disimpan");
                })
                .setNeutralButton("Tambah Akun", (d, which) -> showAddAccount())
                .setNegativeButton("Batal", null)
                .show();
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(14);
        int dp = (int) getResources().getDisplayMetrics().density;
        tv.setPadding(0, 10 * dp, 0, 4 * dp);
        return tv;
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
        controlIo.execute(() -> {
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
                            selectAccount(a);
                            dialog.dismiss();
                            toast("Akun ini sudah tersimpan: " + a.displayName());
                            return;
                        }
                    }
                    try {
                        current = store.add(machineName, fEmail, machineId, machineName, token);
                    } catch (Exception e) {
                        toast("Gagal menyimpan: " + e.getMessage());
                        return;
                    }
                    connected = true;
                    setBtnActive(btnDisconnect, false);
                    machineState = "";
                    resetDesktop();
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

    private void selectAccount(Store.Account account) {
        stopVnc();
        vncRetryAfterMs = 0;
        lastBoxClipboard = null;
        store.setSelected(account.id);
        current = store.selected();
        connected = true;
        setBtnActive(btnDisconnect, false);
        machineState = "";
        cooldownUntilMs = 0;
        resetDesktop();
        updateChrome();
        refreshState();
    }

    private void resetDesktop() {
        panMode = false;
        setBtnActive(btnPan, false);
        desktop.setImageBitmap(null);
        if (lastFrame != null) {
            lastFrame.recycle();
            lastFrame = null;
        }
        resetZoom();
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
                .setItems(items, (d, which) -> selectAccount(accounts.get(which)))
                .setPositiveButton("+ Tambah Akun", (d, which) -> showAddAccount())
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
                    resetDesktop();
                    updateChrome();
                    refreshState();
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    // ------------------------------------------------------------ chrome -

    private void updateChrome() {
        if (current == null) {
            overlay.setVisibility(View.VISIBLE);
            overlayTitle.setText("Belum ada akun");
            overlayMsg.setText("Tambah akun InstaBox dengan menempel token API key "
                    + "dari dashboard InstaBox. Menu utama aplikasi ini adalah "
                    + "tampilan desktop akun yang dipilih.");
            btnOverlayAction.setText("Tambah Akun");
            btnOverlayAction.setEnabled(true);
            statusChip.setText("Belum ada akun — ketuk ikon akun di kiri");
            return;
        }
        if (!connected) {
            overlay.setVisibility(View.VISIBLE);
            overlayTitle.setText("Terputus");
            overlayMsg.setText("Sambungan ke " + current.displayName()
                    + " diputus dari aplikasi. Desktop di box tetap jalan seperti biasa.");
            btnOverlayAction.setText("Sambungkan Lagi");
            btnOverlayAction.setEnabled(true);
        } else if (isRunning()) {
            if (lastFrame != null) {
                overlay.setVisibility(View.GONE);
            } else {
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
        if (current == null || !connected || isRunning()) return;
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
        if (!connected) {
            sb.append(" — terputus");
        } else if (isRunning()) {
            if (vncActive) {
                sb.append(" — jalan • VNC");
                if (rfb != null && rfb.rttMs >= 0) sb.append(" ").append(rfb.rttMs).append("ms");
                sb.append(" • ").append(vncFps).append("fps");
            } else if (useVnc) {
                sb.append(" — jalan • screenshot");
                if (vncFailReason != null) sb.append(" (").append(vncFailReason).append(")");
            } else {
                sb.append(" — jalan • screenshot");
            }
            if (runStartedMs > 0 && maxRunMinutes > 0) {
                long end = runStartedMs + maxRunMinutes * 60000L;
                long left = end - System.currentTimeMillis();
                if (left > 0) sb.append(" • sisa maks ").append(formatDuration(left));
            }
        } else if (!machineState.isEmpty()) {
            sb.append(" — ").append(machineState);
            long left = cooldownUntilMs - System.currentTimeMillis();
            if (left > 0) sb.append(" • cooldown ").append(formatDuration(left));
        } else {
            sb.append(" — memeriksa status…");
        }
        statusChip.setText(sb.toString());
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
