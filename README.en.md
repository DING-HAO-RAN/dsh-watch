[English](README.en.md) | [中文](README.md)

# DSH Watch & Phone

Browse and operate [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) sessions running on your computer from a smartwatch. The watch app in this workspace now uses **only the `ds-harness-remote` plugin's encrypted channel**. The legacy relay server is retired; the desktop executable is now a lightweight, autostart **LAN remote-account handoff helper**.

- Browse sessions by workspace, time, or running state; expand thinking and tool steps
- Send messages, stop generation, answer questions, and approve tool calls
- Choose an agent mode and permission preset for new sessions; change permissions from the session menu and switch modes before the first turn
- Switch models and reasoning effort; inspect usage, context, plans, tasks, and subagents
- Read files mentioned in a session (read-only) and operate a remote terminal
- **First import needs one confirmation on the computer**; afterwards the watch discovers and syncs the local remote account automatically

> Developed for OPPO Watch (Android 11, 466×466 round display), minimum Android 8.0. The `phone/` source is the previous phone client and is not migrated by this change.

## How it works

```
┌────────────┐   Noise IK end-to-end encryption   ┌────────────────────┐   HTTPS/WSS   ┌──────────────────────┐
│ Watch app  │ ◀─────────────────────────────────▶ │ ds-harness-remote  │ ◀────────────▶ │ DSH desktop          │
│ DSH手表.apk │      credentials / sessions /      │ account server     │                │ remote plugin logged in │
└─────┬──────┘      terminals                       └────────────────────┘                └──────────────────────┘
      │ first-time / recovery binding (LAN only)
      ▼
┌────────────────────────────┐
│ Desktop handoff helper     │  Autostart tray app; reads the local logged-in plugin account,
│ DSH中继.exe (small exe)     │  asks for confirmation, then registers a dedicated watch client
└────────────────────────────┘
```

- The helper no longer serves the legacy relay `/api/*` and does not launch cloudflared. It only listens on LAN TCP 19390 and UDP 19391 for discovery and account handoff.
- The computer prompts once for the first binding. Afterwards the watch connects directly to the account server with its own X25519 key and dedicated client credentials; daily traffic does not pass through the helper.
- If watch data is wiped or the binding becomes invalid, tap sync again in settings and confirm on the computer to issue fresh client credentials.
- The plugin's access token normally expires after ten minutes. The helper renews it under the same queue lock used by the plugin, so the refresh-token rotation chain is not broken.

## Computer side

Requirements: Windows 10/11, DSH desktop running, and `ds-harness-remote` installed and logged in (confirmed in DSH's extension/plugin manager).

Local artifact: `dist/DSH中继/DSH中继.exe` (with `使用说明.txt` and `data/`). Launch it by double-clicking; it moves to the system tray. Closing the window does not exit; use the tray menu to quit. It points the per-user autostart entry at its current path.

Build with `scripts/build-app.ps1` using the built-in .NET Framework 4.8 compiler. Keep the bundled `documents/` folder beside the helper. Swipe left on the watch and select 电脑文档 for read-only browsing across drives. The reader uses a temporary DSH terminal, PowerShell 7 and Python with Pillow and pypdfium2. Office previews require the corresponding desktop Office application. [Reader setup](README.md#电脑文档).

## Watch side

Local artifact: `dist/DSH手表.apk`.

1. Start DSH with the remote plugin logged in, then start the desktop helper.
2. Install the APK: `adb install -r "dist/DSH手表.apk"`. If the previous package used a different signing key, uninstall it first (this clears old watch-local data).
3. Open the watch app. On first use it finds the helper on the LAN; click Yes in the confirmation on the computer.
4. The app enters the session list. Later launches sync the account automatically without asking again.

Settings also offers “find and sync the remote account again” and “manually log in to the remote account”. Sessions, questions, approvals, models, usage, files, and terminals all use the `ds-harness-remote` encrypted channel.

## Building from source

### Watch app

Requires JDK 17+, Android SDK platform-35, and build-tools:

```powershell
$env:JAVA_HOME         = "C:\path\to\jdk"
$env:ANDROID_HOME      = "C:\path\to\android-sdk"
$env:WATCH_BUILD_ROOT  = "D:\build\watch-dsh"   # must be outside the project directory
pwsh -File scripts/build.ps1 -WorkRoot .
```

Output: `dist/DSH手表.apk`. Keep the signing key generated at `WATCH_BUILD_ROOT/signing` so later installs can upgrade in place.

### Desktop handoff helper

```powershell
pwsh -File scripts/build-app.ps1 -WorkRoot .
```

Output: `dist/DSH中继/DSH中继.exe`. Only `HandoffProgram.cs`, `RemoteHandoff.cs`, `HandoffForm.cs`, `Autostart.cs`, `StartupLog.cs`, and `Http.cs` are compiled, with no downloads. Existing `data/` bindings in the output directory are preserved across rebuilds.

## Known limits

- First import needs one confirmation on the computer; if the helper is not running or DSH is not logged in to the remote plugin, no account can be handed off on the LAN.
- Windows Firewall must allow TCP 19390 and UDP 19391 for the helper. Use the helper only on a trusted LAN.
- The watch file page lists files seen in session tool steps; only files inside that session's workspace can be opened. This boundary is enforced by the remote plugin.
- Legacy CLI/desktop relay sources remain for history and are no longer started by the helper; the autostart entry points at the new helper.
- The account server is third-party transport infrastructure and sees connection metadata, though payloads are end-to-end encrypted.

## License

[MIT](LICENSE).
