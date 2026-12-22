# DeepSeek Harness for Android

An Android app that runs the DeepSeek Harness **web server on the phone itself** and shows the Web UI inside
the app. Opening the app starts the server; minimising or swiping the app away keeps it running (a
foreground service with a persistent notification). Nothing needs Termux or a PC.

> Status: experimental, built blind. The app code and the CI pipeline were written without an Android SDK or a
> device to test on. If a build or a launch fails, the error text is shown in the app (and the CI log shows the
> build), which is enough to fix it quickly.

## How it works

```
APK
├─ libproot.so, libproot-loader.so, libtalloc.so   proot for Android/aarch64 (from the Termux repo)
├─ assets/rootfs.zip + rootfs.manifest.jsonl       Debian (arm64) with Node 24, git, bash, python3, ripgrep …
│                                                  and @deepseek-ai/dsh installed in /opt/dsh
└─ Kotlin app
   ├─ ServerService   foreground service: unpack runtime on first launch, run
   │                  `proot … dsh --profile web --no-open --port 3080`, restart it if it dies, hold a wake lock
   └─ MainActivity    WebView that opens the login URL (`http://127.0.0.1:3080/?token=…`) the server prints
```

- The Linux root filesystem is unpacked into the app's private storage on first launch (a minute or two).
- `/root` inside Linux is a separate folder, so **your sessions, settings and workspace survive app updates**
  (the workspace is `/root/workspace`; the agent starts there).
- Everything is the official `linux-arm64` build of the harness; nothing is patched.

## Building the APK (GitHub Actions)

1. In the repository's **Actions** tab, enable workflows if GitHub asks (forks have them disabled by default).
2. Run **Android APK** (Actions → *Android APK* → *Run workflow*), or push to the `android-apk` branch.
3. When it finishes, download `deepseek-harness-android.apk` from the run's **Artifacts**, or from the
   **Releases** page (pre-release `android-latest`).

The workflow takes roughly 15–30 minutes. By default it bundles the `@deepseek-ai/dsh` version found in
`apps/cli/package.json`; the *dsh_version* input overrides it.

The APK is signed with `android/sideload.keystore` (a public development key) so that every build can be
installed over the previous one. To use your own key, replace that file (and the passwords in
`app/build.gradle.kts`), or provide `DSH_KEYSTORE_FILE`, `DSH_KEYSTORE_PASSWORD`, `DSH_KEY_ALIAS` and
`DSH_KEY_PASSWORD` as environment variables in the workflow.

## Installing and using

1. Install the APK (allow "install unknown apps" for your browser/file manager).
2. Open **DeepSeek Harness**. On the first launch it unpacks the runtime, then starts the server and opens the UI.
3. In the UI: *Settings → Models* to add your API key, then *Choose workspace* → `/root/workspace`.
4. For on-device models, open *Manage local models* at the bottom of the model menu and download or import a
   GGUF file. Picking it in the model menu starts it and stops the previous one; picking an API model stops it.
5. Accept the "ignore battery optimisation" prompt so Android does not stop the server in the background.
   The notification has a **Stop** button; use it to shut the server down.

Requires Android 7.0+ on an arm64 phone (almost every phone made since 2017).

## Troubleshooting

- **Error screen with a log:** long-press the log text to select/copy it. The full log is also kept in the app's
  private storage (`files/dsh/logs/server.log`).
- **Server stops after a while on Android 12+:** Android limits "phantom" child processes. Turn on
  *Developer options → Disable child process restrictions* (Android 14+), or run once from a PC:
  `adb shell settings put global settings_enable_monitor_phantom_procs false`.
- **Some vendors (Xiaomi, Oppo, Huawei, Samsung…) kill background apps aggressively:** set the app to
  "no restrictions" / "autostart allowed" in the system battery settings.
- **The agent's sandboxed command execution (Landlock) is unavailable** on phones; the harness detects that and
  runs commands without it.
- **Updating:** install the new APK over the old one. The Linux runtime is re-unpacked; `/root` is kept.

## Development notes

- `scripts/fetch-proot.sh` – downloads proot + loader + libtalloc from `packages.termux.dev` into `jniLibs/`.
- `scripts/build-rootfs.sh` – installs dsh for linux/arm64, builds `rootfs/Dockerfile` (QEMU), exports and packs it
  with `scripts/pack_rootfs.py`.
- Both produce files that are git-ignored; `gradle assembleRelease` in this folder needs them to exist.
- `targetSdk` is 28 on purpose (apps targeting 29+ may not execute files from their own data directory).
