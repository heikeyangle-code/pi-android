<p align="right"><a href="README.zh-CN.md">简体中文</a> · <strong>English</strong></p>

<div align="center">
<h1>Pi for Android</h1>
<p><strong>A pocket AI workstation</strong> — zero-blur 120Hz offline reading, Dual-System Ubuntu + Native Termux, and a 4-tier zero-copy hardware video &amp; HyperFrames studio</p>
<p><sub>A third-party Android client built directly on the official Pi SDK (<code>@earendil-works/pi-coding-agent</code> 1.9.0). Not affiliated with the official Pi team.</sub></p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><img src="https://img.shields.io/github/v/release/heikeyangle-code/pi-android?label=Release&style=flat-square" alt="Latest Release" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/releases"><img src="https://img.shields.io/github/downloads/heikeyangle-code/pi-android/total?label=Downloads&style=flat-square" alt="Total Downloads" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/heikeyangle-code/pi-android/ci.yml?branch=main&label=CI&style=flat-square" alt="CI Status" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/stargazers"><img src="https://img.shields.io/github/stars/heikeyangle-code/pi-android?label=Stars&style=flat-square" alt="GitHub Stars" /></a>
<a href="LICENSE"><img src="https://img.shields.io/github/license/heikeyangle-code/pi-android?label=License&style=flat-square" alt="MIT License" /></a>
<img src="https://img.shields.io/badge/Pi%20SDK-1.9.0-6366F1?style=flat-square" alt="Pi SDK 1.9.0" />
<img src="https://img.shields.io/badge/Android-8.0%2B%20%7C%20arm64-4B5563?style=flat-square" alt="Android 8.0+ arm64" />
</p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><strong>Download Latest APK</strong></a> ·
<a href="#dual-system-architecture-ubuntu-2404--native-zero-overhead-termux">Dual-System Linux</a> ·
<a href="#4-tier-zero-copy-hardware-media-engine-pimedia--456-offline-hyperframes">Hardware Video &amp; HyperFrames</a> ·
<a href="#installation--choosing-the-right-apk">Install &amp; Variants</a> ·
<a href="#frequently-asked-questions">FAQ</a>
</p>
</div>

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/hero-en-light.webp" /><img src="docs/assets/hero-en-light.webp" alt="Pi for Android chat interface rendering Markdown tables, MathJax equations, Mermaid diagrams, and highlighted code" width="100%" /></picture>

<p align="center"><img src="docs/assets/demo-chat-en.gif" alt="16-second demo of Pi for Android streaming a Markdown table, MathJax formula, code block, and queued follow-up" width="460" /><br /><sub>16-second demo: streaming layout, offline math, and message queueing (<a href="docs/assets/demo-chat-en.mp4">MP4 video</a>).</sub></p>

<p align="center">
<a href="#clean-offline-reading-your-models--native-workspace">Chat &amp; Code</a> ·
<a href="#dual-system-architecture-ubuntu-2404--native-zero-overhead-termux">Ubuntu + Termux Dual-System</a> ·
<a href="#4-tier-zero-copy-hardware-media-engine-pimedia--456-offline-hyperframes">Create Video &amp; Animations</a> ·
<a href="#oklab-perceptual-theme-studio--zero-blur-120hz-sculpted-ui">OKLab Themes</a> ·
<a href="#for-developers">Under the Hood</a>
</p>

---

## Why Pi for Android?

Most mobile AI tools force a compromise: either a thin cloud-chat wrapper with no local power, or a cramped terminal setup choking on slow CPU-only `ffmpeg` and fragile headless browsers.

**Pi for Android fuses native mobile craft, a Dual-System Linux engine, and Android's SoC hardware media pipeline into a single app:**

- **Dual-System Architecture (Ubuntu 24.04 + Native Zero-Overhead Termux)**: Ships out of the box with a complete **Ubuntu 24.04 ARM64** environment (`PRoot` / `Proroot` / `TAWCROOT` / Root `Chroot`) **and** an optional one-tap **Built-in Native Bionic Termux Second System** that executes directly on the Android kernel with zero container translation overhead. Strictly isolated homes and package managers, unified `/sdcard` and Android Hardware Bridge access. *(Note: the built-in Termux Second System is only available on `sideload28` / `targetSdk <= 28` builds — see below.)*
- **4-Tier Zero-Copy Hardware Media Engine + 456 Offline HyperFrames**: Powered by **Jetpack Media3 1.11** and **Zero-Copy WebView OES** (`studio` + `pimedia` CLI), routing seamlessly from lossless GOP passthrough and single-pass GPU grading/transitions to RenderNode subtitles/Lottie and HTML/CSS/SVG/Three.js/WebGL code-to-video — bundled with **456 offline components/blocks/examples and 19 offline SFX MP3s**, hardware-encoded on your SoC, and **0 prompt tokens when disabled**.
- **OKLab Perceptual Theme Studio & Zero-Blur 120Hz Ceramic UI**: Rebuilt luminance ladders in OKHSL / OKLab with automatic WCAG AA+ contrast guarantees across **12 curated dual-mode master presets (= 24 themes)** and 100% desktop Pi Theme JSON compatibility — paired with zero-blur 120Hz chrome and **AndroidX Navigation 3** dual-page Predictive Back gestures.
- **Official Pi 1.9.0 Minimalist Core**: Runs `@earendil-works/pi-coding-agent` 1.9.0 directly without opinionated bloat (no forced sub-agents or hardcoded web search), staying 100% compatible with upstream extensions, skills, themes, MCP servers, and `~/.pi` layouts.

---

## Dual-System Architecture: Ubuntu 24.04 + Native Zero-Overhead Termux

One app, two complete Linux philosophies — switchable with a tap and cleanly isolated:

| Dimension | Ubuntu 24.04 Container (Bundled Default) | Built-in Termux Second System (Optional One-Tap Install) |
| :--- | :--- | :--- |
| **Execution Layer** | `ubuntu-base 24.04.3 arm64` (`glibc`), launched via container backend | Native Android **Bionic** binaries, relocated byte-for-byte in-place (`com.termux/files` → `app.pi/files/tmx`, exact 16-byte match) and executed directly by the Android kernel |
| **Runtime Engine** | 4 selectable engines: `PRoot` (default), `Proroot`, open-source single-process seccomp `TAWCROOT`, and Root `Chroot` | **Zero container translation & zero `ptrace` overhead** — near bare-metal native speed |
| **Package Ecosystem** | Standard Ubuntu `apt` / `glibc` (broadest compatibility for Linux binaries, Python wheels, Node tooling) | Termux `pkg` / `apt` with automatic ELF relocation hook and fast dual-channel prebuilt bundle + mirror deployment |
| **Isolation & Sharing** | Isolated `$HOME/.pi/agent` & `$HOME/projects` | Isolated `$HOME/.pi/agent` & `$HOME/projects`; shares `/sdcard`, `pimedia` CLI, and the entire Android Native Hardware Bridge |
| **Supported APK Build** | Both **`sideload28`** and **`modern36`** | **⚠️ `sideload28` (`targetSdk = 28`) ONLY** |

> [!IMPORTANT]
> **SDK / APK Variant Requirement for Dual-System**
>
> Starting with Android 10 (API 29), SELinux W^X policy blocks `untrusted_app` processes targeting `targetSdk >= 29` from calling `execve()` on binaries inside app-private storage (`files/`). Because of this OS restriction, **the Built-in Native Termux Second System is ONLY supported on `sideload28` (`targetSdk = 28`) `arm64-v8a` builds** (matching upstream Termux).
>
> The `modern36` (`targetSdk = 36`) build still runs Ubuntu 24.04 containers and every native media/GPU/browser capability, **but cannot enable the built-in Termux Second System**. To use Dual-System, install **`pi-android-*-sideload28-arm64.apk`**.

---

## 4-Tier Zero-Copy Hardware Media Engine, `pimedia` & 456 Offline HyperFrames

Traditional mobile Linux setups (`PRoot` + CPU `ffmpeg` + software headless Chromium) choke on software video encoding, thermal throttling, broken GPU sandboxes, and zero gallery access. **Pi for Android pairs Linux scripting with Android's native SoC hardware pipelines:**

```mermaid
flowchart LR
    U["Linux / Termux Scripts & Assets\n(Python · Node · pimedia CLI · 456 Offline HyperFrames)"]
    B["Local Hardware Bridge\n127.0.0.1 · 256-bit Bearer · Audit Log"]
    T0["Tier 0 · Smart GOP Passthrough\nZero-Reencode Lossless Transmux"]
    T1["Tier 1 · Single-Pass GPU Matrix\nMedia3 Grading / 3D LUT / Transitions / Static HTML Texture Promotion"]
    T2["Tier 2 · VSYNC-Free RenderNode\nCrisp Canvas Subtitles / Typography / Lottie"]
    T3["Tier 3 · Zero-Copy WebView OES\nHTML/CSS/SVG/Three.js/WebGL Multi-Worker Hardware Render"]
    OUT["SoC Hardware H.264 / HEVC MP4\n+ In-Chat ExoPlayer Preview + Gallery Export"]

    U <--> B
    B --> T0 & T1 & T2 & T3 --> OUT
```

### 4 Focused Native Tools Across 4 Opt-In Capability Groups

| Capability Group | Tool | What It Does in Practice |
| :--- | :--- | :--- |
| **Media Library** | `media_library`<br>*(direct)* | Query & sort system `MediaStore` albums with SQL duration/width/date filters; batch inspect tracks, HDR, and EXIF/XMP; edit full UTF-8/CJK EXIF+XMP or strip GPS privacy tags; extract smart thumbnails, keyframes, contact sheets, and timeline strips (`Media3 FrameExtractor`, optional `inlineImage` attachment for vision models); detect scene cuts, run GPU anomaly scans, perform **BS.1770-5** loudness/BPM/beat/VAD audio analysis, and export finished media straight to Gallery. |
| **Hardware Studio** | `studio`<br>*(direct)* | **4-Tier Zero-Copy Media3 1.11 Hardware Engine** (`check` / `still` / `preview` / `render` / `pdf` / `cache_clear`): smart lossless GOP passthrough, single-pass GPU grading/3D LUT/transitions (automatically promotes static HTML to a resident GPU texture with zero per-frame WebView redraw), VSYNC-free RenderNode captions & Lottie, and Zero-Copy WebView OES **HyperFrames** composition (HTML/CSS/SVG/Canvas2D/Three.js/WebGL/ECharts) with multi-instance hardware encoder scaling, content-addressed segment caching, and in-pipeline `verifyFrames` visual verification. |
| **Hardware Web Browser** | `web_browser`<br>*(deferred)* | Persistent GPU-accelerated Chromium WebView sessions with isolated `ProfileStore` cookies: async JS `eval`, click/type/scroll, DOM extraction, network capture, full-page stitched screenshots (`inlineImage`), and native vector PDF export (`PdfDocument`). |
| **Shizuku Device Shell** | `android_shizuku`<br>*(direct)* | Official **Shizuku AIDL `UserService`** (Sui-compatible) for ADB (`uid=2000`) or Root shell commands over OS pipes (up to 4 MiB streaming output), privileged package queries, and `getprop` inspection. |

### Built-In `pimedia` CLI & Offline Creative Library (Both Ubuntu & Termux)

Whenever media capabilities are enabled, `pimedia` is available directly on `PATH` in **both Ubuntu and Termux**:
- **`pimedia catalog` / `pimedia add`**: Search and install from **456 bundled offline HyperFrames components, motion blocks, and examples** (packed in a compact 1.1 MB Brotli bundle).
- **`pimedia themes`**: Apply curated motion typography and color themes out of the box.
- **`pimedia sfx`**: Browse and wire **19 bundled offline SFX MP3s** directly into timelines.
- **5 Bundled Media Skills**: Exposed automatically via `resources_discover` only when media/studio is active (0 context overhead when off).

> **Zero-token & background-safe by design**: All four capability groups are **disabled by default (0 prompt tokens)** and can be paused per session. Long hardware renders automatically run inside a foreground service + WakeLock with live progress notifications (including **Android 16 `Notification.ProgressStyle`**) and one-tap **Cancel**, and finished renders play right inside Chat via **ExoPlayer**.

---

## OKLab Perceptual Theme Studio & Zero-Blur 120Hz Sculpted UI

- **OKHSL / OKLab Perceptual Color Engine**: Surface ladders are synthesized in perceptual lightness space so dark themes stay crisp and faithful to their author palette without muddy over-darkening, while guaranteeing **WCAG AA+ contrast** across every canvas, hue (`0°–360°`), and mood (`Minimal` / `Balanced` / `Vibrant`).
- **12 Dual-Mode Curated Master Presets (= 24 Themes)**: *Claude Warm, Solarized, Vesper Mint, Kanagawa, Everforest, Rosé Pine, Catppuccin, Tokyo Night, Nord, Gruvbox, Flexoki,* and *Pure Mono (OLED)* — plus full 100% compatibility with desktop **Pi Theme JSON** import/export.
- **Zero-Blur 120Hz Ceramic Chrome & Navigation 3**: Heavy real-time GPU blur is completely gone in favor of 7-stop smoothstep edge scrims, a unified monoblock floating composer, hierarchical Steer / Follow-up queue tray, and **AndroidX Navigation 3** dual-page Predictive Back transitions.

---

## Clean Offline Reading, Your Models & Native Workspace

### Clean, Offline Reading
Offline rendering for Markdown, tables, **MathJax 4** equations, **Mermaid 12** diagrams, and syntax-highlighted code with jitter-free streaming. Registers as an **Android System Share Target** (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) for sharing photos, videos, audio, PDFs, or text straight from any app, and opens long replies in a dedicated **Copy Studio** for effortless selection.

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f1-reading-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f1-reading-en-light.webp" /><img src="docs/assets/f1-reading-en-light.webp" alt="Offline MathJax equations, Mermaid diagrams, syntax-highlighted code, and full-screen Copy Studio" width="100%" /></picture>

### Your Models, Your History (Powered by Pi SDK 1.9.0)
Sign in with OAuth subscription accounts (showing `signedInLabel` account badges), API keys, or any OpenAI / Anthropic / Gemini (including **`google-interactions`**) gateway. One-tap **Fetch Models** preserves upstream `reasoning_levels` / `thinkingLevelMap` across all 7 thinking tiers (`off` → `xhigh`/`max`), now with **Pi 1.9.0 `label` / `rank` search & stable rank sorting**, `/tree` session branching, and local JSONL storage.

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f2-models-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f2-models-en-light.webp" /><img src="docs/assets/f2-models-en-light.webp" alt="Model and provider picker, thinking depth and context ring controls, and /tree session branching" width="100%" /></picture>

### Hands-On Workspace & Native Multi-Format Viewers
Pick any folder so the agent can inspect files, edit code with word-level inline diffs, and run commands while you jump into the built-in **multi-tab PTY terminal** (Ubuntu or Termux). Includes O(1) directory browsing, automatic UTF-8 / UTF-16 / GB18030 detection, chunked streaming for large files, native **PDF / SVG / ZIP·JAR·APK / HTML / ExoPlayer** previews, and an on-demand **Session Changes** sheet.

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f3-coding-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f3-coding-en-light.webp" /><img src="docs/assets/f3-coding-en-light.webp" alt="Tool cards with word-level inline diffs, workspace file explorer, and built-in multi-tab PTY terminal" width="100%" /></picture>

---

## Minimalist Core, Full Pi Ecosystem & Virtual TUI

Running the official `@earendil-works/pi-coding-agent` 1.9.0 SDK directly keeps the core lean (no bundled sub-agents or rigid web-search workflows) while staying 100% compatible with upstream extensions, skills, prompt templates, keybindings, MCP servers, and Code Mode. Desktop terminal extensions render cleanly on phones via the **Virtual TUI** (80-column desktop floor with smooth horizontal scroll, edge fade, clickable links, and extracted quick-action chips).

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f4-ecosystem-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f4-ecosystem-en-light.webp" /><img src="docs/assets/f4-ecosystem-en-light.webp" alt="Extensions and skills management alongside MCP servers and Code Mode orchestration" width="100%" /></picture>

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f6-virtual-tui-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f6-virtual-tui-en-light.webp" /><img src="docs/assets/f6-virtual-tui-en-light.webp" alt="Mobile Virtual TUI cell grid panel and floating extension widget above the composer" width="100%" /></picture>

---

## Comparison

| Aspect | Cloud Chat Wrappers | Termux + CLI pi | Pi for Android |
| :--- | :--- | :--- | :--- |
| **Reading & Craft** | Vendor-dependent UI & limited themes | Plain terminal text on narrow screens | Zero-blur 120Hz ceramic UI, 24 OKLab master themes, offline MathJax 4 & Mermaid 12 |
| **Local Linux Runtime** | File uploads only; no local runtime | Bionic Termux only; manual setup | **Dual-System Ubuntu 24.04 (4 engines) + Native Termux**, PTY terminal & native multi-format viewers |
| **Models & Data Control** | Usually cloud-hosted accounts & logs | Local storage & bring-your-own models | Local JSONL; OAuth, API keys, Fetch Models, 7-tier thinking map & `/tree` branching |
| **Video, Motion & GPU** | Cloud-only or unsupported | Slow CPU FFmpeg & fragile PRoot Chrome | **4-Tier Zero-Copy Media3 1.11**, **456 Offline HyperFrames**, **`pimedia` CLI**, **GPU WebView** & **Shizuku** |
| **Desktop Pi TUI Extensions** | Incompatible | Native terminal; awkward on touchscreens | Virtual TUI projection (80-col floor, smooth horizontal scroll & action chips) |

---

## Installation & Choosing the Right APK

**Requirements**: Android 8.0 (API 26) or newer on an `arm64-v8a` device. **No Root and no separate Termux installation required.**

### Which APK Variant Should I Download?

| APK Variant | `targetSdk` | Ubuntu 24.04 Container | Built-in Native Termux Second System (Dual-System) | Hardware Studio / Media / Browser | Recommended For |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **`pi-android-*-sideload28-arm64.apk`** | **28** | ✅ Supported | **✅ Fully Supported (Zero-Overhead Native Exec)** | ✅ Supported | **🌟 Recommended for almost everyone & all Dual-System users** |
| **`pi-android-*-modern36-arm64.apk`** | 36 | ✅ Supported | ❌ **Unavailable** (Android 10+ W^X restriction) | ✅ Supported | Testing `targetSdk 36` behavior without needing built-in Termux |

### Quick Start

1. Download **`pi-android-*-sideload28-arm64.apk`** from [GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases/latest) and install it.
2. Open the app and wait briefly while the first launch unpacks the bundled runtime.
3. Open **Settings → Models & Providers** to sign in via OAuth, enter an API key, or fetch models from your gateway.
4. *(Optional)*
   - Deploy or switch to the **Built-in Termux Second System** in **Settings → Runtime & Dual-System** (requires `sideload28`).
   - Enable **Media Library**, **Hardware Studio**, **Web Browser**, or **Shizuku** in **Settings → Device Capabilities**.
   - Future updates install in place via **Settings → App Updates** without wiping your conversations, themes, or installed packages.

---

## Frequently Asked Questions

<details>
<summary>1. Why does the app say the Built-in Termux Second System is unavailable on my install?</summary>

Check whether you installed the `modern36` (`targetSdk = 36`) APK. On Android 10+, SELinux W^X blocks `execve()` inside app-private `files/` for apps targeting API 29+. **The Built-in Native Termux Second System requires the `sideload28` (`targetSdk = 28`) `arm64-v8a` build.** Install `sideload28` from GitHub Releases to unlock full Dual-System support.

</details>

<details>
<summary>2. Do I need Root or Linux knowledge?</summary>

No. Everyday chat, system-shared media, and even hardware video editing or HyperFrames motion graphics via `studio` work entirely through natural language without touching a terminal.

</details>

<details>
<summary>3. Do the Ubuntu and Termux systems overwrite each other's files?</summary>

No. Both systems maintain strictly separate roots, environment variables, package managers (`apt`/glibc vs `pkg`/Bionic), and user directories (`~/.pi/agent` and `~/projects`), while seamlessly sharing `/sdcard`, `pimedia`, and the Android Native Hardware Bridge.

</details>

<details>
<summary>4. Why aren't web search or sub-agents built in?</summary>

Pi for Android follows Pi's minimalist philosophy: no forced sub-agents or bloated built-in workflows wasting context tokens. Because it runs the official `@earendil-works/pi-coding-agent` 1.9.0 SDK directly, install any upstream Pi extension, skill, or MCP — or ask the AI right inside chat to find, install, or write one for you (and opt into `web_browser` whenever you need a live hardware browser).

</details>

<details>
<summary>5. Where are chats stored, and are native device capabilities token-efficient?</summary>

Sessions (JSONL), settings, and credentials stay locally on your device with no developer backend, analytics, or ad SDKs. All four native capability groups are **disabled by default (0 prompt tokens)**, can be paused per session, and communicate strictly over `127.0.0.1` with a per-session 256-bit Bearer token and write-ahead JSONL audit logging.

</details>

<details>
<summary>6. How much storage space does it need, and how do I upgrade safely?</summary>

The APK is ~155 MB (bundling Ubuntu 24.04 ARM64, Node.js, Git, ripgrep, fd, offline math/diagram engines, and 456 offline HyperFrames + 19 SFX assets). Plan for ~1 GB free after first-launch extraction (plus ~1 GB if you also deploy the optional Termux Second System). Upgrade in place via **Settings → App Updates** or by installing a newer APK of the same variant — your chats, themes, and environments remain intact.

</details>

<details>
<summary>7. How do I choose among Ubuntu's four engines (PRoot / Proroot / TAWCROOT / Chroot)?</summary>

Stick with **PRoot** for widest compatibility. **Proroot** and open-source single-process seccomp **TAWCROOT** (built from source in CI) reduce syscall overhead with automatic probe fallback; rooted devices can also enable **Chroot (Root)** for native-speed Ubuntu with safe mount cleanup. See [docs/runtime-engines.md](docs/runtime-engines.md). For zero-overhead native execution without Root, switch to the **Built-in Termux Second System** on `sideload28`.

</details>

<details>
<summary>8. Why is it not on Google Play?</summary>

The recommended `sideload28` build pins `targetSdk 28` so Android 10+ allows executing local binaries from app storage (required for the built-in Termux Second System and local toolchains), which conflicts with Google Play's target API requirement, and uses a fixed sideload signing key for seamless in-place updates.

</details>

---

## Data, Permissions, and Risks

- **Data flow**: Zero analytics or ad SDKs. Traffic goes strictly to your configured model providers, MCP servers, websites you instruct the browser to visit, Ubuntu/Termux package mirrors, and manual GitHub Release update checks.
- **Core permissions**: `INTERNET` for model endpoints; `FOREGROUND_SERVICE` (`specialUse`) + `WAKE_LOCK` + `POST_NOTIFICATIONS` to keep long turns and hardware renders alive with live progress notifications; `MANAGE_EXTERNAL_STORAGE` only when picking an external folder as a workspace; `usesCleartextTraffic` for local loopback bridges and Markdown `http://` images.
- **Optional capability permissions**:
  - **Media Library**: Requests media permissions only when granted (supports Android 14+ partial photo selection).
  - **Hardware Studio & Web Browser**: Operate on workspace files and Android hardware codecs/WebView without extra sensitive runtime permissions.
  - **Shizuku Device Shell**: Connects via official Shizuku `UserService` only if you install and authorize Shizuku yourself. Grants ADB (`uid=2000`) or Root shell execution — enable only when needed and pause per session afterward.

---

## For Developers

<details>
<summary>Architecture, protocol docs, CI guards, building from source, and asset regeneration</summary>

### Architecture Overview

```mermaid
flowchart TB
    A["Android Native UI (Kotlin · Jetpack Compose · Navigation 3 · OKLab Theme Studio)"]
    B["Offline Render Pipeline (GFM · MathJax 4 · Mermaid 12) · Virtual TUI · Multi-Tab PTY · Native Viewers (PDF/SVG/ZIP/HTML/ExoPlayer)"]
    C["Typed JSONL Frame Protocol (seq · epoch · backpressure)"]
    D["Node.js SDK Host (host.bundle.mjs + builtin:pi-android-bridge)"]
    E["Official @earendil-works/pi-coding-agent 1.9.0 SDK"]
    F1["System 1: Ubuntu 24.04 ARM64 / Node 24\n(PRoot · Proroot · TAWCROOT · Root Chroot)"]
    F2["System 2: Native Bionic Termux (sideload28 / targetSdk <= 28 only)\nZero Container Overhead · 16-Byte ELF Relocation · pimedia CLI"]
    G["Android Native Hardware Bridge (127.0.0.1 · 256-bit Bearer · Audit Log)\n4-Tier Zero-Copy PiStudioEngine (Media3 1.11 / GPU / RenderNode / WebView OES + 456 HyperFrames) · WebView Browser · MediaStore · Shizuku UserService"]

    A --> B --> C <--> D --> E
    D --> F1
    D --> F2
    D <--> G
```

- **Technical documentation**: [Architecture](docs/sdk-host/architecture.md) · [Wire Protocol](docs/sdk-host/protocol.md) · [SDK Upgrading](docs/sdk-host/upgrading.md) · [Runtime Engines](docs/runtime-engines.md) · [AGENTS.md](AGENTS.md)
- **Automated CI & cold-start guards**: Every push runs 6 GitHub Actions jobs (`tawcroot` NDK build, `SDK Host` contract + 394 runtime checks including `import-audit`, `Static safety guards` including cold-start & i18n checks, `JVM unit tests`, `APK modern36`, and `APK sideload28`).

### Building from Source

```bash
git clone https://github.com/heikeyangle-code/pi-android.git
cd pi-android

# 1. Run SDK host checks, startup guards, and unit tests
node tools/sdk-host/contract.mjs
node tools/sdk-host/test.mjs
node tools/check-startup-perf.mjs
./gradlew :protocol:test :app:testDebugUnitTest

# 2. Fetch runtime bundles and assemble the Release APK
node tools/fetch-runtime.mjs
./gradlew :app:assembleSideload28Release   # Full Dual-System support (targetSdk 28)
# or ./gradlew :app:assembleModern36Release
```

### Regenerating README Assets

```bash
# Requires Python 3, Playwright, Chromium, ffmpeg, and cwebp
python3 tools/readme-assets/render.py
```

Generator sources live in [tools/readme-assets/](tools/readme-assets/) and write to [docs/assets/](docs/assets/).

</details>

## Community and Feedback

- Report bugs or request features in [GitHub Issues](https://github.com/heikeyangle-code/pi-android/issues).
- Follow releases and changelogs on [GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases).

## Contributing

Issues and pull requests are welcome. Before submitting changes, please read [AGENTS.md](AGENTS.md) for cold-start performance guards, rendering rules, and bilingual requirements. If you edit anything under `app/src/main/assets/guest/sdk-host/` or `app/src/main/assets/pi-extensions/pi-android-bridge/`, run `node tools/sdk-host/build-bundle.mjs` and verify that static guards and tests pass.

## License and Acknowledgements

Released under the [MIT License](LICENSE). Third-party components bundled inside the APK are distributed under their respective upstream licenses; see **Settings → Open-Source Licenses** inside the app or [app/src/main/assets/licenses/](app/src/main/assets/licenses/) for the full manifest and license texts.

Acknowledgements:

- **[@earendil-works/pi-coding-agent](https://www.npmjs.com/package/@earendil-works/pi-coding-agent)**: Core agent session, tools, extensions, and MCP runtime.
- **[AndroidX Jetpack Media3](https://developer.android.com/media/media3)**, **[AndroidX Navigation 3](https://developer.android.com/guide/navigation)** & **[AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit)**: 4-tier hardware video composition (`Transformer`), GPU effects (`Effect`), playback (`ExoPlayer`), frame/metadata inspection (`Inspector`), Predictive Back navigation, `ProfileStore`, and `WebViewAssetLoader`.
- **[Termux](https://github.com/termux)**: `terminal-emulator`, `terminal-view`, `proot`, `libandroid-shmem`, and the native Bionic package ecosystem.
- **[proroot](https://github.com/coderredlab/proroot)**: Optional experimental container runtime (proprietary component redistributed unmodified; see `proroot-license.txt`).
- **[wmww/tawc](https://github.com/wmww/tawc)**: Experimental single-process `seccomp` container backend `tawcroot` (MIT).
- **Offline rendering engines**: [Mermaid](https://github.com/mermaid-js/mermaid) and [MathJax](https://github.com/mathjax/MathJax) for vector diagrams and math equations.
- **Android rendering and system libraries**: [JetBrains Markdown](https://github.com/JetBrains/markdown), [AndroidSVG](https://bigbadaboom.github.io/androidsvg/), [jsoup](https://jsoup.org/), [SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml), and [Shizuku API](https://github.com/RikkaApps/Shizuku-API).
- **Bundled fonts**: IBM Plex Sans SC, JetBrains Mono, Geist Mono, Source Han Serif CN, and LXGW WenKai.
