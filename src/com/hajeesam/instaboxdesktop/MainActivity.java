package com.hajeesam.instaboxdesktop;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Browser-style InstaBox viewer: accounts are stored by API token
 * (encrypted on device), and tapping an account creates its real VNC
 * viewer link (POST /v1/machines/{id}/desktop/stream, interactive)
 * and opens it full-screen in a WebView — the same noVNC viewer the
 * dashboard uses. Closing the viewer revokes the link.
 */
public class MainActivity extends Activity {
    private static final int BG = 0xff101418;
    private static final int CARD = 0xff1b222b;
    private static final int TEXT = 0xfff2f5f8;
    private static final int MUTED = 0xff9fb0c0;
    private static final int ACCENT = 0xff2fbf71;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newCachedThreadPool();
    private Store store;

    private FrameLayout root;
    private LinearLayout homeScreen;
    private LinearLayout viewerScreen;
    private ListView accountList;
    private TextView homeStatus;
    private TextView viewerTitle;
    private WebView webView;
    private ProgressBar progress;

    private final List<Store.Account> accounts = new ArrayList<>();
    private final Map<String, String> states = new HashMap<>();
    private Store.Account viewing;
    private String viewingUrl;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new Store(this);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        buildHome();
        buildViewer();
        setContentView(root);
        showHome();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private TextView label(String text, int size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private Button button(String text, boolean accent) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(accent ? ACCENT : CARD);
        return b;
    }

    // ------------------------------------------------------------ home ---

    private void buildHome() {
        homeScreen = new LinearLayout(this);
        homeScreen.setOrientation(LinearLayout.VERTICAL);
        homeScreen.setPadding(dp(16), dp(20), dp(16), dp(16));

        TextView title = label("InstaBox Desktop", 24, TEXT);
        homeScreen.addView(title);
        TextView sub = label("Ketuk akun untuk membuka desktop VNC aslinya.", 14, MUTED);
        sub.setPadding(0, dp(4), 0, dp(12));
        homeScreen.addView(sub);

        accountList = new ListView(this);
        accountList.setDividerHeight(dp(8));
        accountList.setDivider(null);
        accountList.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        accountList.setOnItemClickListener((parent, view, pos, id) -> openAccount(accounts.get(pos)));
        accountList.setOnItemLongClickListener((parent, view, pos, id) -> {
            accountOptions(accounts.get(pos));
            return true;
        });
        homeScreen.addView(accountList);

        homeStatus = label("", 13, MUTED);
        homeStatus.setPadding(0, dp(8), 0, dp(8));
        homeScreen.addView(homeStatus);

        Button add = button("+ Tambah Akun (tempel token API)", true);
        add.setOnClickListener(v -> addAccountDialog());
        homeScreen.addView(add);

        root.addView(homeScreen);
    }

    private void showHome() {
        viewing = null;
        viewingUrl = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        viewerScreen.setVisibility(View.GONE);
        homeScreen.setVisibility(View.VISIBLE);
        refreshAccounts();
    }

    private void refreshAccounts() {
        accounts.clear();
        accounts.addAll(store.list());
        renderAccounts();
        if (accounts.isEmpty()) {
            homeStatus.setText("Belum ada akun. Tambahkan token API dari dashboard InstaBox "
                    + "(scope machines:read + machines:write). Token hanya disimpan terenkripsi di HP ini.");
            return;
        }
        homeStatus.setText(accounts.size() + " akun tersimpan • ketuk untuk buka VNC • tahan lama untuk opsi");
        for (Store.Account acc : accounts) {
            bg.execute(() -> {
                try {
                    String state = machineState(store.token(acc), acc.machineId);
                    ui.post(() -> {
                        states.put(acc.id, state);
                        renderAccounts();
                    });
                } catch (Exception ignored) {
                }
            });
        }
    }

    private void renderAccounts() {
        List<String> rows = new ArrayList<>();
        for (Store.Account acc : accounts) {
            String state = states.get(acc.id);
            String dot = state == null ? "…" : ("running".equals(state) ? "● jalan" : "○ " + state);
            StringBuilder sb = new StringBuilder(acc.displayName()).append("   ").append(dot);
            if (acc.email != null && !acc.email.isEmpty()) sb.append("\n").append(acc.email);
            rows.add(sb.toString());
        }
        accountList.setAdapter(new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_1, rows) {
            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                TextView t = (TextView) super.getView(pos, convertView, parent);
                t.setTextColor(TEXT);
                t.setBackgroundColor(CARD);
                t.setPadding(dp(16), dp(14), dp(16), dp(14));
                t.setTextSize(16);
                return t;
            }
        });
    }

    private String machineState(String token, String machineId) throws Exception {
        JSONObject resp = Api.machines(token);
        JSONArray machines = resp.optJSONArray("machines");
        if (machines != null) {
            for (int i = 0; i < machines.length(); i++) {
                JSONObject m = machines.getJSONObject(i);
                if (machineId.equals(m.optString("id"))) return m.optString("state", "");
            }
        }
        return "";
    }

    // ---------------------------------------------------------- viewer ---

    private void buildViewer() {
        viewerScreen = new LinearLayout(this);
        viewerScreen.setOrientation(LinearLayout.VERTICAL);
        viewerScreen.setBackgroundColor(Color.BLACK);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(BG);
        bar.setPadding(dp(8), dp(6), dp(8), dp(6));

        Button back = button("‹ Akun", false);
        back.setOnClickListener(v -> closeViewer());
        bar.addView(back);

        viewerTitle = label("", 16, TEXT);
        viewerTitle.setPadding(dp(10), 0, dp(10), 0);
        viewerTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        viewerTitle.setOnLongClickListener(v -> {
            String js = "(function(){var ids=[];"
                    + "document.querySelectorAll('[id]').forEach(function(e){ids.push(e.id)});"
                    + "return location.href+'\\n'+ids.join(', ');})()";
            webView.evaluateJavascript(js, value -> {
                String text = value == null ? "(kosong)" : value;
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("DOM", text));
                new AlertDialog.Builder(this)
                        .setTitle("Struktur halaman viewer (sudah disalin)")
                        .setMessage(text)
                        .setPositiveButton("OK", null)
                        .show();
            });
            return true;
        });
        bar.addView(viewerTitle);

        Button reload = button("⟳", false);
        reload.setOnClickListener(v -> {
            if (viewing != null) openAccount(viewing);
        });
        bar.addView(reload);

        Button copy = button("Salin Link", false);
        copy.setOnClickListener(v -> {
            if (viewingUrl == null) return;
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("InstaBox VNC", viewingUrl));
            toast("Link VNC disalin. Hati-hati: siapa pun yang punya link ini bisa "
                    + "mengontrol desktop sampai link kedaluwarsa atau viewer ditutup.");
        });
        bar.addView(copy);

        Button external = button("Browser ↗", false);
        external.setOnClickListener(v -> {
            if (viewingUrl == null) return;
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(viewingUrl)));
        });
        bar.addView(external);
        viewerScreen.addView(bar);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.GONE);
        viewerScreen.addView(progress);

        webView = new WebView(this);
        webView.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                // Pin the noVNC control bar open: in a phone WebView it
                // collapses to an edge handle that is hard to open, so
                // the drag/keyboard/clipboard/settings tools look missing.
                String js = "(function(){"
                        + "var css='[id*=control_bar]{left:0!important;transform:none!important;"
                        + "opacity:1!important;visibility:visible!important;display:block!important}"
                        + "[id*=control_bar_anchor]{display:none!important}';"
                        + "var st=document.createElement('style');st.textContent=css;"
                        + "document.head.appendChild(st);"
                        + "var a=document.querySelector('[id*=control_bar_anchor]');"
                        + "if(a){a.click();}"
                        + "var bars=document.querySelectorAll('[id*=control_bar]');"
                        + "bars.forEach(function(b){b.classList.remove('noVNC_hidden');"
                        + "b.style.left='0';b.style.transform='none';});"
                        + "})()";
                view.evaluateJavascript(js, null);
                ui.postDelayed(() -> view.evaluateJavascript(js, null), 2000);
                ui.postDelayed(() -> view.evaluateJavascript(js, null), 5000);
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int p) {
                progress.setVisibility(p >= 100 ? View.GONE : View.VISIBLE);
                progress.setProgress(p);
            }
        });
        viewerScreen.addView(webView);
        viewerScreen.setVisibility(View.GONE);
        root.addView(viewerScreen);
    }

    private void openAccount(Store.Account acc) {
        viewing = acc;
        homeScreen.setVisibility(View.GONE);
        viewerScreen.setVisibility(View.VISIBLE);
        viewerTitle.setText(acc.displayName() + " — membuat link VNC…");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progress.setVisibility(View.VISIBLE);
        webView.loadUrl("about:blank");
        bg.execute(() -> {
            try {
                String token = store.token(acc);
                String state = machineState(token, acc.machineId);
                if (!"running".equals(state)) {
                    final String stateNow = state;
                    ui.post(() -> viewerTitle.setText(acc.displayName()
                            + " — box " + stateNow + ", menyalakan…"));
                    try {
                        Api.resume(token, acc.machineId);
                    } catch (Exception ignored) {
                        // cooldown / already resuming: poll below decides
                    }
                    for (int i = 0; i < 30 && !"running".equals(state); i++) {
                        Thread.sleep(2000);
                        state = machineState(token, acc.machineId);
                    }
                    if (!"running".equals(state)) {
                        throw new Exception("box belum jalan (" + state
                                + "). Mungkin masih cooldown, coba lagi sebentar.");
                    }
                }
                // Ensure the desktop itself is started, then mint the link.
                try {
                    Api.desktopAction(token, acc.machineId, "start");
                } catch (Exception ignored) {
                }
                JSONObject stream = Api.desktopStream(token, acc.machineId, 3600, false);
                String url = stream.optString("url", "");
                if (url.isEmpty()) throw new Exception("link VNC kosong dari server");
                ui.post(() -> {
                    if (viewing != acc) return;
                    viewingUrl = url;
                    viewerTitle.setText(acc.displayName() + " — VNC");
                    webView.loadUrl(url);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    progress.setVisibility(View.GONE);
                    viewerTitle.setText(acc.displayName() + " — gagal");
                    toast("Gagal membuka VNC: " + friendly(e));
                });
            }
        });
    }

    private void closeViewer() {
        Store.Account acc = viewing;
        webView.loadUrl("about:blank");
        if (acc != null) {
            // Revoke the link so it cannot be reused after closing.
            bg.execute(() -> {
                try {
                    Api.revokeStream(store.token(acc), acc.machineId);
                } catch (Exception ignored) {
                }
            });
        }
        showHome();
    }

    @Override
    public void onBackPressed() {
        if (viewerScreen.getVisibility() == View.VISIBLE) {
            closeViewer();
        } else {
            super.onBackPressed();
        }
    }

    // -------------------------------------------------------- accounts ---

    private void addAccountDialog() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(8), dp(20), 0);
        EditText tokenInput = new EditText(this);
        tokenInput.setHint("Token API InstaBox (ibk_…)");
        layout.addView(tokenInput);
        EditText labelInput = new EditText(this);
        labelInput.setHint("Nama akun (opsional)");
        layout.addView(labelInput);
        TextView note = label("Buat token di dashboard InstaBox dengan scope "
                + "machines:read + machines:write. Token disimpan terenkripsi di HP ini saja, "
                + "jangan kirim token lewat chat.", 13, MUTED);
        note.setPadding(0, dp(8), 0, 0);
        layout.addView(note);

        new AlertDialog.Builder(this)
                .setTitle("Tambah Akun InstaBox")
                .setView(layout)
                .setPositiveButton("Simpan", (d, w) -> {
                    String token = tokenInput.getText().toString().trim();
                    String labelText = labelInput.getText().toString().trim();
                    if (token.isEmpty()) {
                        toast("Token kosong");
                        return;
                    }
                    homeStatus.setText("Memeriksa token…");
                    bg.execute(() -> {
                        try {
                            JSONObject resp = Api.machines(token);
                            JSONArray machines = resp.optJSONArray("machines");
                            if (machines == null || machines.length() == 0) {
                                throw new Exception("token valid tapi tidak ada machine di akun ini");
                            }
                            JSONObject m = machines.getJSONObject(0);
                            String machineId = m.optString("id");
                            String machineName = m.optString("name");
                            String email = "";
                            try {
                                JSONObject me = Api.me(token);
                                email = me.optString("email");
                                if (email.isEmpty() && me.has("user")) {
                                    email = me.getJSONObject("user").optString("email");
                                }
                            } catch (Exception ignored) {
                            }
                            for (Store.Account a : store.list()) {
                                if (machineId.equals(a.machineId)) {
                                    ui.post(() -> toast("Akun itu sudah tersimpan: " + a.displayName()));
                                    return;
                                }
                            }
                            Store.Account added = store.add(labelText, email, machineId, machineName, token);
                            ui.post(() -> {
                                toast("Akun tersimpan: " + added.displayName());
                                refreshAccounts();
                            });
                        } catch (Exception e) {
                            ui.post(() -> {
                                homeStatus.setText("");
                                toast("Gagal: " + friendly(e));
                            });
                        }
                    });
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void accountOptions(Store.Account acc) {
        new AlertDialog.Builder(this)
                .setTitle(acc.displayName())
                .setItems(new String[]{"Buka VNC", "Ganti Nama", "Hapus Akun dari HP"}, (d, which) -> {
                    if (which == 0) {
                        openAccount(acc);
                    } else if (which == 1) {
                        EditText input = new EditText(this);
                        input.setText(acc.displayName());
                        new AlertDialog.Builder(this)
                                .setTitle("Ganti Nama")
                                .setView(input)
                                .setPositiveButton("Simpan", (d2, w2) -> {
                                    store.rename(acc.id, input.getText().toString().trim());
                                    refreshAccounts();
                                })
                                .setNegativeButton("Batal", null)
                                .show();
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle("Hapus " + acc.displayName() + "?")
                                .setMessage("Hanya token tersimpan di HP yang dihapus. Box InstaBox tidak dihapus.")
                                .setPositiveButton("Hapus", (d2, w2) -> {
                                    store.remove(acc.id);
                                    states.remove(acc.id);
                                    refreshAccounts();
                                })
                                .setNegativeButton("Batal", null)
                                .show();
                    }
                })
                .show();
    }

    private String friendly(Exception e) {
        if (e instanceof Api.ApiException) {
            Api.ApiException ae = (Api.ApiException) e;
            if (ae.status == 401 || ae.status == 403) {
                return "token ditolak (" + ae.status + ") — pastikan scope machines:read + machines:write";
            }
            return "server menolak (" + ae.status + ")";
        }
        String msg = e.getMessage();
        return msg == null ? e.toString() : msg;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
