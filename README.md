<p align="center">
  <img src="./assets/logo.png" alt="Chuchu logo" width="48" height="48" />
</p>

<h1 align="center">Chuchu</h1>

<p align="center">
 A Modern, Better, Native Android SSH client powered by libghostty
</p>

<p align="center">
  <a href="https://github.com/jossephus/chuchu/releases/latest">Download Latest</a> ·
  <a href="https://github.com/jossephus/chuchu/releases/">ChangeLog</a> ·
</p>

---


<table align="center" cellpadding="10">
  <tr>
    <td><img src="./assets/sample-3.jpg" alt="Chuchu sample 3" height="420" /></td>
    <td><img src="./assets/sample-2.jpg" alt="Chuchu sample 2" height="420" /></td>
    <td><img src="./assets/sample-1.jpg" alt="Chuchu sample 1" height="420" /></td>
    <td><img src="./assets/sample-4.jpg" alt="Chuchu sample 4" height="420" /></td>
</table>

Chuchu is a native Android SSH client powered by libghostty, a terminal-first Compose UI, and has support for both standard SSH and Tailscale SSH workflows.

### Features 
- tailscale, ssh password + key authentication
- image display using libghostty's kitty image protocol support
- more than 400 themes from the official ghostty repository
- configurable accessory keys and custom terminal actions
- per-host post-connect actions that autorun a selected custom action after SSH/Mosh connects or reconnects
- encrypted local import/export backups for SSH keys and server profiles
- SFTP file browser with upload and one-tap download; downloads stream to the folder you pick, show progress and can be cancelled
- beautiful and working terminal renderer with fully working resize, scrollback, focus, modifier keys, mouse actions 

### Clipboard shortcuts

With a hardware keyboard in the terminal:

| Shortcut | Action |
| --- | --- |
| `Ctrl+Shift+C` | Copy selected terminal text to the Android clipboard. No selection leaves the clipboard unchanged. |
| `Ctrl+Shift+V` | Paste the Android clipboard using the terminal's existing bracketed-paste handling. |

Each press performs the action once; holding the keys does not paste repeatedly.
`Ctrl+C` and `Ctrl+V` without Shift remain terminal input.

### Session menu

Swipe right from the left edge of the terminal to open the session menu. It
lists the sessions open on the current host (tap to switch, `x` to close) and
has **+ new session**, which opens another session on the same host: a separate
SSH connection, or a new tmux session on hosts that use tmux. Below that are
shortcuts to files, tmux sessions, all tabs, settings and the host list. Tap
outside, swipe left or press Back to close it.

With Android gesture navigation the very edge belongs to the system back
gesture, except in a 200 dp band around the middle of the screen. Elsewhere,
start the swipe a little in from the edge.

### Links

Tap an `http://`, `https://` or `www.` URL shown in the terminal to open it.
A confirmation shows the full URL with **Open** and **Copy** choices, because
the text comes from the remote host. URLs wrapped onto the next row are joined,
including TUI wraps such as Claude Code's that leave a small right margin and
indent the continuation row. Japanese or other non-ASCII text directly after a
URL is not included.

Links to the server's own machine (`localhost`, `127.0.0.1`, `0.0.0.0`,
`[::1]`), such as a dev server's `http://localhost:3000`, open through an SSH
tunnel: Chuchu opens a separate SSH connection to that tab's host, listens on
the same port on the phone (or a free one when it is taken) and opens the
phone's browser there. If nothing is listening on that port on the server, or
the server disallows forwarding (`AllowTcpForwarding no`), a message says so.
The tunnel stays up while a tab for that host is open and stops when the last
one closes. Local shell tabs open such links directly.

### Linux environment

The host list has a **linux** card next to the Android **local shell**. The
first **install** downloads Ubuntu Base 24.04 LTS (about 30 MB) from
`cdimage.ubuntu.com`, checks it against a SHA-256 pinned in the app and unpacks
it into the app's private storage (about 100 MB). **open** gives a bash login
shell as root with `apt`, so you can install compilers, Python, git, editors or
run a local web server; `http://localhost:...` links open in the phone's
browser. **remove** deletes the environment and everything installed in it.

As in Termux, a shell that exits cleanly (`exit`, Ctrl+D) closes its tab; this
applies to the Android local shell too. When it ends with a non-zero status or
is killed, the tab stays with its output and `[process completed (code N) -
press Enter to close]`.

It runs through [PRoot](https://github.com/termux/proot) (the Termux fork),
which emulates root and `chroot` with ptrace inside the normal app sandbox; no
root, Termux or extra app is needed. Limitations follow from that:

- no systemd or other init system, no kernel modules, no mounts, no real root
  powers outside the environment; services have to be started by hand
- system calls are traced, so programs run somewhat slower than natively
  (most noticeably package installs and builds with many small processes)
- `TERM` is `xterm-ghostty` (its terminfo is compiled in at install); install
  `tzdata` once for the phone's time zone to apply in new shells
- on Android 12 and later the system may kill background programs when an app
  starts many child processes ("phantom process" limit). Long builds are safer
  with the app in front. On Android 12L and later `adb shell settings put
  global settings_enable_monitor_phantom_procs false` lifts the limit (on 14+
  also "Disable child process restrictions" in developer options)
- the environment is excluded from cloud backup and device transfer

PRoot is GPL-2.0 and is shipped as `libproot.so` / `libproot-loader.so`; it is
built from source at the commit pinned in `zig-src/src/vendor/proot/build.zig.zon`
(with talloc, LGPL-3.0, from samba.org).

## Status

Chuchu is in active development. I am daily driving it and improving any issues i found in the way. Join the journey and report any bugs you find. And I welcome any contributions.


### Getting Started

Checkout our [releases](https://github.com/jossephus/chuchu/releases) and download the APK from there.

- **Stable:** the latest non-prerelease build
- **Nightly:** every push to `main` publishes a rolling prerelease at the [`nightly`](https://github.com/jossephus/chuchu/releases/tag/nightly) tag

I don't have a personal Play Store account right now (and I can't open one because of the payment limitation in my country, feel free to contact me if you want to publish it.)


## Stack

- Kotlin + Jetpack Compose for the Android app
- Zig for native build orchestration and JNI/native bridge code
- Ghostty VT for terminal emulation
- `libssh2` + `openssl` for the current native SSH path
- Room for local data storage


### Development - Prerequisites

If you have nix installed, the following three steps will get you started

1. nix develop - will set you up with everything you will need.
2. running 'make build' will build the native code needed 
3. running 'make app' will build the apk and install it in a connected device. 

If you don't have nix installed, you will need

1. setup tools
- Android Studio - This will set up the needed Android SDK, Android NDK and Java runtime (JDK 17+).
- Zig 0.17.0
2. build the native library

Set `ANDROID_NDK_HOME` or `ANDROID_NDK_ROOT`, then build the JNI library for Android arm64:

```sh
zig build jni -Dtarget=aarch64-linux-android
```

That copies `libchuchu_jni.so` into `app/src/main/jniLibs/arm64-v8a/`.

3. From android studio run 
```sh
./gradlew assembleDebug
```

For a manual debug APK, run the native build first, then assemble the app:

```sh
make build
cd android && ./gradlew assembleDebug
```

The APK should include `lib/arm64-v8a/libchuchu_jni.so`; without it native SSH/key generation will fail on device.

## Inspiration

I have been using [vvterm](https://github.com/vivy-company/vvterm) on iOS for the past few weeks and i really liked it.  This project came from my desire to have native ssh client but for android.

## Project Name
chuchu is one of my favorite characters from the amharic book [Yesinbit Kelemat](https://www.goodreads.com/book/show/30759971) [translated to colors of adios]. 

## Demo

<p align="center">
  <img src="./assets/chuchu_demo.gif" width="400" alt="Chuchu demo" />
</p>

