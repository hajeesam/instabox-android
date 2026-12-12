<p align="center">
  <img src="docs/assets/hero.svg" alt="InstaBox Desktop for Android — all your InstaBox accounts by token, main screen is the live desktop." width="100%">
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-green.svg" alt="MIT license"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3ddc84.svg" alt="Android 8.0+">
  <img src="https://img.shields.io/badge/dependencies-none-brightgreen.svg" alt="No dependencies">
  <img src="https://img.shields.io/badge/build-no%20Gradle-blue.svg" alt="Builds without Gradle">
</p>

# InstaBox Desktop (Android)

**Every InstaBox account you own, stored by its API token — and the main
screen is the live desktop itself, not a menu.**

[InstaBox](https://instabox.sh) gives each account a cloud Linux desktop.
If you run several accounts (the free plan is one machine per account),
checking on them from your phone means logging into each dashboard one by
one. This app fixes that: paste each account's API token once, then switch
between desktops with one tap, click and type right from the phone, and
resume sleeping machines without opening a browser.

```
┌──┬──────────────────────────────────────┐
│👤│                                      │
│✥ │         live desktop 1920×1080       │
│⌨ │   tap = click · long-press = right   │
│🔑│   pinch = zoom · drag = pan          │
│📋│                                      │
│⛶ │                                      │
│⚙ │     ● bantaruta — jalan • 2j 13m     │
│⏻ │                                      │
└──┴──────────────────────────────────────┘
   noVNC-style control bar on the left edge
```

## Features

- **Accounts by token** — add an account by pasting its InstaBox API key.
  The app validates it against the API, labels it by machine name and
  account email, and stores it. Switch, rename, or remove accounts any
  time (removing deletes only the stored token, never the machine).
- **Desktop first** — opening the app lands directly on the selected
  account's live desktop, refreshing about every 1.2 seconds.
- **noVNC-style control bar** — the same menu layout as the noVNC viewer,
  every button functional:
  - 👤 **Account** — switch accounts, add, rename, remove.
  - ✥ **Drag mode** — drag to pan the viewport; pinch to zoom in any
    mode; long-press to reset zoom.
  - ⌨ **Keyboard** — typing panel: send text and Enter to the desktop.
  - 🔑 **Extra keys** — Esc, Tab, Ctrl/Alt modifiers (also apply to the
    next tap, for ctrl+click), arrows, Home/End, PgUp/PgDn, F1–F12,
    Ctrl+C/V/A/Z, Backspace, Delete.
  - 📋 **Clipboard** — paste long text or a password from your phone and
    have it typed into the desktop.
  - ⛶ **Fullscreen** — immersive mode, desktop edge to edge.
  - ⚙ **Settings** — refresh speed, image quality, keep screen awake.
  - ⏻ **Disconnect** — stop watching without touching the machine;
    reconnect in one tap.
- **Touch control** — tap to click (forgiving: finger drift up to 28dp
  still counts, with a green ring showing where the tap landed),
  double-tap to double-click, long-press for right click, pinch to zoom,
  drag to pan when zoomed, and one-finger drag at fit scale drags the
  mouse in the box (select text, move windows) like noVNC. The control
  bar collapses with its edge handle when it covers what you want to tap.
- **Sleep-aware** — machines auto-suspend after 30 minutes idle and cool
  down after their max run. The app shows the state, the remaining run
  time or cooldown countdown, and a one-tap **Resume** button.
- **Tokens stay on the phone** — encrypted with AES-256-GCM using a key in
  the Android Keystore that never leaves the device. No server, no
  analytics, no account with us. The only network traffic is HTTPS to
  `api.instabox.sh` with your own token.
- **Tiny and dependency-free** — plain Java, Android framework only, no
  AndroidX, no Gradle. Builds with `aapt2 + javac + d8` in seconds.

## How the desktop view works

The InstaBox API has no desktop or VNC endpoint. What it does have is
`exec` (run a command in the box) and a files endpoint — and each box runs
an Xvnc desktop at 1920×1080 with `scrot` and `xdotool` installed. So:

```mermaid
sequenceDiagram
    participant App as Android app
    participant API as api.instabox.sh
    participant Box as InstaBox machine
    loop every ~1.2 s while running
        App->>API: POST /v1/machines/{id}/exec<br/>DISPLAY=:1 scrot -o -q 70 /tmp/shot.jpg
        API->>Box: run command
        App->>API: GET /v1/machines/{id}/files/content?path=/tmp/shot.jpg
        API-->>App: ~80 KB JPEG frame
    end
    App->>API: POST exec<br/>DISPLAY=:1 xdotool mousemove x y click 1
    Note over App,Box: tap coordinates mapped to 1920×1080
```

A frame is ~80 KB and captures in ~30 ms inside the box, so the view feels
live for checking and clicking, at roughly 60 KB/s while you watch. It is
not 60 fps VNC — for heavy GUI work the dashboard VNC view is still
smoother — but for "is it running, what's on screen, click that, type
this" it is exactly enough, and it works for every account from one app.

## Install

Download `instabox-desktop.apk` from the
[latest release](https://github.com/hajeesam/instabox-android/releases),
open it on your Android phone, and allow installation from your browser or
file manager when Android asks. Requires Android 8.0+.

The release APK is signed with a sideload key (not Play Store). Android
will warn about installing outside the Play Store — that is expected for
any APK you install directly. If you prefer, build it yourself below and
sign with your own key.

## Add your accounts

1. In each InstaBox account's dashboard, create an API key with
   `machines:read` and `machines:write` scopes.
2. In the app, tap **+ Akun** and paste the token. The app checks it,
   finds the machine, and saves the account.
3. Repeat per account. Tap the account name at the top to switch;
   long-press an account in the list to rename or remove it.

Never send your token through chat or email to anyone — paste it only into
the app on your own phone.

## Build from source

Needs a JDK 17 and the Android SDK (platform 34, build-tools 34.0.0):

```bash
git clone https://github.com/hajeesam/instabox-android.git
cd instabox-android
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
./build.sh
# → instabox-desktop.apk
```

`build.sh` compiles resources with `aapt2`, Java with `javac`, dexes with
`d8`, aligns, and signs. If `signing/debug.keystore` does not exist it
generates a sideload key (kept out of git) so your updates install over
the old version. For public distribution, replace it with your own
keystore and keep the password secret.

## Project layout

```
AndroidManifest.xml
build.sh
res/                        layout, drawables, adaptive icon
src/com/hajeesam/instaboxdesktop/
  MainActivity.java         desktop view, gestures, dialogs, polling
  Api.java                  InstaBox REST client + screenshot/control
  Store.java                account storage, Keystore token encryption
```

## Limitations

- One machine per account is shown (the free-plan shape). If an account
  has several machines, the first one is used.
- Frame rate is ~1 fps by design — enough to see and click, not for video
  or dragging. There is no drag gesture yet.
- Typing sends the whole text at once via `xdotool type`; very long text
  or exotic Unicode may be slow or imperfect in some apps inside the box.
- The app cannot create accounts or API keys — that stays in the InstaBox
  dashboard, where it belongs.

## FAQ

**Is my token safe in this app?**
It is encrypted with AES-256-GCM; the key lives in the Android Keystore
and cannot be exported. The app has no server and sends the token only to
`api.instabox.sh` over HTTPS. It is open source — read `Store.java` and
`Api.java` and check.

**Why does the desktop update once a second instead of smoothly?**
Because the API offers screenshots, not a video stream. Each frame is a
real screenshot of the box, so what you see is always true — just at
~1 fps. Polling pauses when the app is in the background or the machine
is asleep, so it does not burn data or keep the box awake.

**The machine says cooldown. Can I force it awake?**
No — cooldown is InstaBox's free-plan limit after the max run time. The
app counts it down and enables Resume the moment it ends.

**Does watching the desktop keep the machine awake?**
Screenshot execs are activity in the box, but do not rely on this app as a
keepalive: Android will pause polling when the app is backgrounded, and
the max-run cap applies regardless.

## Contributing

Issues and PRs welcome: drag gestures, multi-machine accounts, pinch zoom,
a widget with account status. Keep the rules: no dependencies, tokens
never leave the device except to `api.instabox.sh`, desktop stays the
main screen.

## License

MIT — see [LICENSE](LICENSE).
