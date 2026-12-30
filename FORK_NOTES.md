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

## Suggested next steps (not built yet)
1. **SFTP in the Android file picker**: a DocumentsProvider backed by an SSH library (e.g. sshj) so each saved server shows up in the system Files app and in every app's file picker. The natural follow-up to this work.
2. **Built-in X11**: Termux:X11's `lorie` module is already built as a library that a host app can embed, with the host's application id. Embedding it in this app makes X11 a tab of Termux itself with no second APK. It needs minSdk 24, the Kotlin plugin and the CMake/NDK build, so it's a bigger change than the `x11` command here.
3. **VNC viewer as a native screen** (instead of TigerVNC inside X11), with saved VNC servers next to saved SSH connections.
4. **Mosh support** per connection (roaming mobile connections); `mosh` is already packaged.
5. **Encrypted secrets**: passphrases kept in the Android Keystore with biometric unlock, fed to `ssh-agent`.
6. **Session restore**: reopen saved SSH tabs after the app is killed.
7. Phone, SMS and camera: better left to Termux:API (`termux-sms-send`, `termux-telephony-call`, `termux-camera-photo`) than rebuilt, since they need dangerous permissions.
