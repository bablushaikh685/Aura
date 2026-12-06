# AURA IDE — Source Code & Termux Build / Install Guide

AURA IDE is a zero-dependency native Android agentic IDE with 15 AI providers (including OpenCode Zen/Go, NVIDIA NIM, OpenRouter, OpenAI, Gemini, Groq, DeepSeek, Ollama), MCP server integration, Swarm 4× mode, Plan/Auto/Manual modes, native PDF/DOC/TXT generation, AI web research, and Termux APK building.

## 1. Prerequisites on Android

1. Install **Termux** (recommended from F-Droid or GitHub Releases, not the outdated Play Store version).
2. Download `AURA.zip` to your Android `Download` folder (`/storage/emulated/0/Download/AURA.zip`).

## 2. One-Time Termux Setup Commands

Open Termux and grant shared storage access so Termux can read `/storage/emulated/0/Download`:

```bash
termux-setup-storage
```

Install the required build tools (the build script also installs any missing ones automatically):

```bash
pkg update -y && pkg upgrade -y
pkg install -y openjdk-17 aapt2 d8 apksigner zip unzip curl
```

## 3. Extract, Build, and Install AURA IDE (One-Line Command)

```bash
unzip -qo /storage/emulated/0/Download/AURA.zip -d ~ && bash ~/AURA/build-termux.sh
```

What `build-termux.sh` does automatically:
1. Checks and installs any missing Termux build tools.
2. Downloads and caches the full Google Android SDK Platform 34 `android.jar` (with `resources.arsc`) to `~/.cache/antigravity-ide/android-34.jar` (one-time download; subsequent rebuilds take ~5–10 seconds).
3. Only if you run it with `AURA_ENABLE_TERMUX_BRIDGE=1`: enables `allow-external-apps=true` in `~/.termux/termux.properties` so AURA's AI can compile your generated Android apps via Termux (off by default because it lets other apps with the RUN_COMMAND permission run Termux commands).
4. Compiles resources (`aapt2`), compiles Java 8 sources (`javac`), converts to DEX (`d8`), signs the APK (`apksigner`), and copies it to `/storage/emulated/0/Download/AURA.apk`.
5. Launches the Android Package Installer automatically if `termux-open` is available.

### Manual Install Command (if installer doesn't open automatically)

```bash
termux-open /storage/emulated/0/Download/AURA.apk
```

Or open your Android **Files** app → **Downloads** → tap **`AURA.apk`** → **Install**.

## 4. Source Code Structure (`AURA.zip`)

| Path | Purpose |
| :--- | :--- |
| `AndroidManifest.xml` | App manifest, permissions, foreground service, boot receiver, and file ContentProvider |
| `build-termux.sh` | Automated Termux APK build & signing pipeline |
| `src/com/antigravity/ide/MainActivity.java` | Full-screen dark WebView host, native file/image chooser, lifecycle hooks |
| `src/com/antigravity/ide/AgentRuntime.java` | Persistent runtime singleton owning session state, live streaming flush, and auto-restore |
| `src/com/antigravity/ide/AgentHarness.java` | Multi-turn agent loop, Swarm 4× pipeline, Plan/Auto/Manual modes, context compaction |
| `src/com/antigravity/ide/LlmClient.java` | OpenAI-compatible SSE streaming client, adaptive rate-limit pacing, 6-retry backoff |
| `src/com/antigravity/ide/ConfigStore.java` | 15-provider API registry, token modes, plugins, customization, and custom instructions |
| `src/com/antigravity/ide/ToolRegistry.java` | Function schemas for file ops, shell, GitHub, APK build, research, docs, memory |
| `src/com/antigravity/ide/WorkspaceManager.java` | Sandboxed workspace tree, file I/O, search, diffing, project deletion |
| `src/com/antigravity/ide/UtilityManager.java` | Native GitHub zipball cloner, Jetpack/Android/PHP scaffolding, Termux APK builder |
| `src/com/antigravity/ide/McpManager.java` | Native MCP JSON-RPC 2.0 HTTP / Streamable-HTTP client (`tools/list`, `tools/call`) |
| `src/com/antigravity/ide/BrowserResearchManager.java` | Built-in AI web search and readable page extraction |
| `src/com/antigravity/ide/DocumentGenerator.java` | Native multi-page `.pdf` (`PdfDocument`), Word `.doc`, and `.txt` file generator |
| `src/com/antigravity/ide/ChatHistoryStore.java` | Local JSON persistence for saved chat sessions |
| `src/com/antigravity/ide/MemoryStore.java` | Cross-project persistent user & AI memory store |
| `src/com/antigravity/ide/AgentForegroundService.java` | Background service with WakeLock, WifiLock, Direct-Reply notification, `onTaskRemoved` stop |
| `src/com/antigravity/ide/BootReceiver.java` | Auto-starts background service after reboot when enabled |
| `src/com/antigravity/ide/ApkContentProvider.java` | Serves `.apk`, `.pdf`, `.doc`, and `.txt` files securely to Android viewers/installer |
| `src/com/antigravity/ide/IdeJsBridge.java` | JavaScript ↔ Native Java bridge (single token-gated `call` entry point) |
| `src/com/antigravity/ide/SecretBox.java` | Encrypts API keys and the GitHub token with an Android Keystore AES-GCM key |
| `src/com/antigravity/ide/NetGuard.java` | Blocks agent web fetches to private/local addresses (`java -ea NetGuard` runs its self-check) |
| `assets/ide/index.html`, `styles.css`, `app.js` | AURA IDE UI, OpenCode-style activity timeline, code editor, preview, shell, settings |
| `res/drawable/ic_launcher_vector.xml` | Swooping **A** vector launcher icon |

## 5. Quick First-Run Setup Inside AURA

1. Grant **Storage & Notifications**, **Install Built APKs**, and **Unrestricted Battery** on the welcome screen.
2. Open **Settings (⚙) → API** to pick any of the 15 providers (e.g., **OpenCode Zen** works right away with its pre-filled `public` free token, or add your **NVIDIA NIM** / **OpenRouter** API key).
3. Tap **Use This Provider** → **Save All**.
