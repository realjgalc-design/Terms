# Termux fork: SSH manager, SFTP, file picker, X11/VNC helpers

These are changes on top of termux-app master. Everything new is in:

- `app/src/main/java/com/termux/app/ssh/` (saved SSH connections)
- `app/src/main/java/com/termux/app/files/` (Android file picker, helper commands)
- `app/src/main/assets/fork-scripts/` (`termux-pick`, `termux-export`, `x11`, `vnc`)
- Small hooks in `TermuxActivity`, `TermuxTerminalSessionActivityClient`, the drawer layout, `AndroidManifest.xml` and `strings.xml`.

## What you get

### Saved SSH connections
Drawer → **SSH** (or long-press the terminal → *SSH connections*).
- Tap a connection to open it in a new terminal tab. Long-press for: Open SFTP, Copy my key to this server (`ssh-copy-id`), Edit, Duplicate, Add to home screen (pinned shortcut that connects in one tap), Delete.
- Fields: name, host (you can type `user@host:port` in one go), port, user, private key, plus Advanced: jump host, local forwards, SOCKS port, a command to run after login (e.g. `tmux new -A -s main`), extra ssh arguments, keep-alive, compression, agent forwarding.
- **Generate key** creates `~/.ssh/id_ed25519` if you don't have one and prints the public key.
- Stored in `~/.termux/ssh_connections.json` (inside Termux home, so your backups cover it). Each save also writes a managed block at the top of `~/.ssh/config`, so every saved connection works in the shell too: `ssh home-lab`, `sftp home-lab`, `scp file home-lab:`, `rsync`, `git`. Lines you wrote outside that block are left alone.
- Passwords are never stored. Use keys (Generate key → Copy my key to this server).
- If openssh isn't installed, the session offers to `pkg install openssh` for you.

### SFTP
Per connection: *Open SFTP* starts an interactive `sftp` session with the same host, port, key and jump host. Combined with the file picker you can pull a file into Termux from Drive/Downloads and `put` it to the server, or `get` and then `termux-export` it.

### Android file picker
Drawer → **Files**:
- *Import files into <current dir>* / *Import a folder into <current dir>*: the system picker (Downloads, Drive, SD card, USB, any documents provider). No storage permission needed.
- *Export a file or folder…*: browse the Termux file system, tap a file to save it anywhere via the picker, or export a whole folder.
- *Open Termux home in the Files app*.

From the shell:
```
termux-pick                 # pick files, copy them into $PWD, print their paths
termux-pick -d ~/projects   # pick a whole folder
termux-pick -m 'image/*'    # only images
termux-export report.pdf build/   # save files/folders anywhere via the picker
```
`termux-pick` waits for you and prints the copied paths, so `vim "$(termux-pick)"` works.

### X11 and VNC, without the setup dance
```
x11 xfce4-session         # starts the Termux:X11 server if needed, opens its window, runs the program
x11 firefox
x11 --no-show xterm       # don't switch to the X11 window
vnc 192.168.1.20:1        # TigerVNC viewer inside the X11 window
vnc --ssh home-lab localhost:1   # tunnel through a saved SSH connection
```
`DISPLAY` defaults to `:0` in new shells, so anything graphical goes to the X11 window. Missing packages (`termux-x11-nightly`, `tigervnc`) are offered for install on first use. You still need the Termux:X11 app installed (see signing below).

## Building

No Android SDK was available where these changes were written, so the full APK was **not built here**. The new Java classes were compile-checked against the Android 14 framework, and the SSH argument and `~/.ssh/config` logic was run in a small test. Build it one of two ways:

1. **GitHub (easiest)**: push this tree to a GitHub repository of yours. The included workflow `.github/workflows/debug_build.yml` builds APKs on every push. Download them from the Actions run's artifacts.
2. **Locally**: Android Studio, or `./gradlew assembleDebug` with the Android SDK + NDK 29 installed. The build downloads the bootstrap zips from GitHub.

Install the `universal` or `arm64-v8a` APK.

## Package name and signing: read before installing

- **Keep the package name `com.termux`.** Every package in the Termux repos is compiled with the path `/data/data/com.termux/files/usr` baked in (`TERMUX_APP__PACKAGE_NAME` in termux-packages `scripts/properties.sh`). Renaming the app means building your own bootstrap and hosting your own package repository for thousands of packages. Not worth it unless you need both apps side by side.
- **Signatures must match.** Termux and its plugins (API, X11, Boot, Widget, ...) share one Linux user via `sharedUserId`, and Android only allows that when all are signed with the same key. Android also refuses to update an app with a different key, so you must **uninstall your current Termux first, which erases its home folder**. Back up first: `termux-setup-storage; tar czf /sdcard/termux-home.tgz -C ~ .` (and restore after).
- **Shortcut:** debug builds of termux-app, Termux:API and Termux:X11 all use the same public test key (`testkey_untrusted.jks`, identical in each repo). So a debug build of this fork works with the **GitHub release/debug APKs** of Termux:API and Termux:X11 as they are. It will **not** work with F-Droid or Play Store plugins; uninstall those.
- The test key is public, so anyone could sign an "update" for these apps. For daily use, create your own keystore and sign the fork and the plugins you use with it (rebuild each plugin with the same `signingConfigs`).

## Round 2 (branch `round-2`)

### SFTP servers in the Android file picker
Every saved SSH connection appears as a location in the system Files app and in any app's
"Open" / "Save as" picker (Android 7+). Browse, open, save, create folders, rename and delete on
the server directly.
- Uses the connection's key (or `~/.ssh/id_ed25519`, `id_ecdsa`, `id_rsa`) and jump host.
- Host keys are checked against `~/.ssh/known_hosts`. A server you have never connected to from
  the terminal is refused: connect once with Connect, accept the key, then it works.
- A key whose passphrase is locked behind your fingerprint can't be used here (there is no screen
  to ask on), so such servers are hidden from the picker.

### Saved key passphrases (Android Keystore)
In a connection's editor, type the key passphrase. It is encrypted with a Keystore key and stored
in the app's private storage, never in the Termux home. By default it is locked: Connect asks for
your fingerprint, face or screen lock first. On connect the key is loaded into one shared
`ssh-agent` (socket `$PREFIX/var/run/termux-app-ssh-agent.sock`), and new shells export
`SSH_AUTH_SOCK` for it, so `ssh`, `scp`, `git` and `rsync` in the terminal reuse the unlocked key.

### Mosh
Tick "Use mosh" on a connection to connect with mosh (keeps the session through network changes
and sleep). Long-press offers "Connect with plain SSH" too. The server needs `mosh-server`.

### Reopen SSH tabs after Android kills Termux
Tabs opened from the SSH screen are remembered. If Android kills the app, the next start asks
"Reopen SSH sessions?" with the list. Tabs you closed yourself are not offered.

### Built-in VNC viewer
SSH screen → **VNC servers**. Save servers (address like `192.168.1.20:1` or `host::5901`),
optionally "Connect through" a saved SSH connection, which tunnels inside the app (no `ssh -L`
needed). Password is saved encrypted if you choose. In the viewer: tap = click, long press =
right click, drag = drag, two fingers = scroll, pinch = zoom; bottom bar has Keyboard, Pan, Ctrl,
Alt, Esc, Tab, arrows, Paste, Disconnect. From the shell: `vnc --native pc:1` or
`vnc --native --ssh homelab localhost:1`. Plain `vnc` still opens TigerVNC inside X11.
Supports VNC password auth and Raw/CopyRect/ZRLE (tested against x11vnc: pixel-exact).

### Built-in X11
Termux:X11's `lorie` library can be compiled into this app, so there is no second APK and no
`termux-x11-nightly` package. The X server runs from this app's own APK.
- Build: run `scripts/setup-embedded-x11.sh` (clones termux-x11 v1.03.06 with its submodules into
  `external/termux-x11`), then build as usual. Without that folder the app builds as before and
  uses the separate Termux:X11 app. The CI workflow builds both: the `-x11-` artifact is the
  embedded one.
- Use: `x11 xfce4-session`, `x11 firefox`, `vnc host:1`, or long-press the terminal → "Open X11
  desktop". The first run installs `xkeyboard-config`. A "Termux:X11" launcher icon also appears.
- The embedded build needs Android 7+ (minSdk 24) and can't be combined with the apt-android-5
  bootstrap.
- **Not built or run yet**: this is wired up from Termux:X11's own embedding support, but its
  native build could only be tried by the CI. If the `-x11-` build fails, the regular build is
  unaffected.

## Still left to Termux:API
Phone, SMS and camera: `termux-sms-send`, `termux-telephony-call`, `termux-camera-photo`.
