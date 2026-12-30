---
name: hyperframes
description: Author and render deterministic HTML/CSS/SVG/GSAP/Lottie/Canvas/WebGL videos on Pi Android's 3-Tier Media3 Hardware + Unified Chromium/WebCodecs HyperFrames v0.10.82 Studio (`studio` tool and `pimedia` CLI). Includes official HyperFrames craft docs, runtimes guide, 13 frame presets, 3 CSS themes, 13 GLSL shader transitions, bundled `@hyperframes/lint`, and 461 bundled offline registry components/blocks/examples.
---

# HyperFrames v0.10.82 on Pi Android Studio

HyperFrames turns a single deterministic `index.html` composition (and optional `[data-composition-src]` sub-compositions) into a frame-accurate hardware-encoded video. On Pi Android, **there is no desktop Framey app, no cloud login, and no telemetry** — **Media3** handles lossless Tier 0 passthrough, Tier 1 hardware video/effects, decoupled multi-track hardware `<audio>` mixing, and `MediaCodec` encoding, while Tier 2 **Unified Chromium + WebCodecs Studio** renders HTML/CSS/SVG/Canvas/WebGL and hardware-decoded `<video>` inside one unified Blink/Skia/Viz render tree (with Span-Aware Smart Rendering automatically fast-pathing pure footage spans and static overlays).

## Authoring Contract (Deterministic & Seek-Driven)

1. **Root composition & sub-compositions (`[data-composition-src]`)**:
   - Declare root `<div data-composition-id="root" data-width="1080" data-height="1920" data-fps="30" data-duration="10s">` (seconds like `8s`, `mm:ss`, or `8000ms`), plus optional `data-bg="#0A0A0C"`.
   - Split multi-scene projects cleanly into `compositions/*.html` files wrapped in `<template>` and mounted via `<div data-composition-id="scene-1" data-composition-src="compositions/scene-1.html" data-start="0s" data-duration="4s">`. Relative timing (`data-start="scene-1"`, `data-start="scene-1 + 0.5s"`, `data-start="scene-1 - 0.25s"`), scoped CSS/JS, SVG ID collision isolation, `data-hidden`, and `data-playback-start` are resolved automatically at compile time.
   - Declare editable variables with `data-composition-variables='[{"id":"accent","default":"#ff5500"}]'` and override per-mount via `data-variable-values='{"accent":"#00d4ff"}'` or CLI `--vars`. Variables bind to both `var(--accent)` / `var(--hf-accent)`, `data-var-text`, `data-var-src`, and `window.__hyperframes.getVariables()`.
2. **Real media layers (`<video>` and `<audio>`)**:
   - Place `<video src="..." data-start="0s" data-in="1s" data-out="5s" data-playback-rate="1.0" data-volume="1.0" data-has-audio="true">` (also supports `data-media-start`, `data-playback-start`, `data-hidden`) and `<audio id="..." src="..." data-start="0s" data-duration="10s" data-playback-rate="1.0" data-volume="0.5" data-fade-in="400ms" data-fade-out="600ms" data-auto-duck="true" loop>`. Keep `data-volume` between `0` and `3.98` (`1.0 = 0 dB`, `3.98 = +12 dB`).
   - **Web Audio DSP & Groups**: Official `data-fx-chain` (EQ, compressor, reverb, delay, filter, gain, etc.), `fx.*` `data-automation` lanes, `<hf-audio-group id="...">` / `data-audio-group="..."` buses, and root master bus `data-fx-chain` are natively baked offline via Chromium `OfflineAudioContext` + bundled upstream `hf-audio-fx.js`, then mixed sample-accurately by Media3.
   - **Unified HTML & `<video>` compositing**: In Tier 2 (`tier2_hyperframes_oes`), `<video>` is hardware-decoded via Chromium WebCodecs directly inside the unified Blink/Skia/Viz render tree, while Media3 handles decoupled multi-track hardware audio mixing and hardware video encoding. Place HTML/CSS/SVG/Canvas/WebGL freely behind, between, or above `<video>` with arbitrary `z-index`, full native CSS `transform` (2D/3D + `perspective`), `filter`, `backdrop-filter`, `mix-blend-mode`, `clip-path`, `mask-image`, `border-radius`, `box-shadow`, WebGL `texImage2D(video)`, `<script src="/pi-runtime/shader-transitions.js"></script>` (13 official GLSL transitions via `window.HyperFramesShaderTransitions`), WebGL VFX (`data-vfx-chain`: `fractalNoise`, `displacementMap`, `lumaMatte`, `noise`, `waveWarp`), WebGL Color Grading (`data-color-grading` / `data-color-group` / `<hf-color-group>` with wheels, RGB/Hue curves, secondary HSL, 3D `.cube` LUTs, blur/bloom/grain), and GL FBO sub-frame motion blur (`data-motion-blur="on"`, `data-motion-blur-shutter`, `data-motion-blur-samples`).
   - You can also omit `<video>` from HTML and pass Tier 1 `clips` (plus `audioTracks`/`effects`/`audioEffects`) alongside `htmlPath`/`html` in one `studio` spec for Hybrid rendering (when Media3-only clip effects such as `.cube` LUTs or `blur_bg` are used, set `background: transparent` on `html`, `body`, and `[data-composition-id]`).
   - Local relative files, `/sdcard/...`, workspace paths, and `content://` MediaStore URIs all work. Prefer local/offline scripts over `https://` CDN links so mobile renders never stall on flaky networks.
3. **Deterministic animation protocols (no `requestAnimationFrame` clock loops!)**:
   Pi Studio waits for `document.fonts.ready`, `<img>` decoding, Three.js `DefaultLoadingManager`, D3 `window.__hfD3`, dotLottie `isLoaded`, active `.cube` LUTs, and `window.__hf.buildReady` before frame 0, then seeks every frame deterministically via all official HyperFrames hooks:
   - **GSAP**: `window.gsap.globalTimeline` and per-scene `window.__timelines["<composition-id>"]` (automatically offset by each scene's `data-start` + `data-playback-start`), with official `wiggle(n, type, amplitude)` ease patched automatically.
   - **CSS `@keyframes` / Web Animations API & SVG SMIL**: `document.getAnimations()` and SVG `<animate>`/`<animateTransform>`/`<animateMotion>`/`<set>` are paused and seeked to exact local clip time.
   - **Custom Canvas / Three.js / WebGL / Generative**: Listen to `window.addEventListener("hf-seek", (e) => renderAt(e.detail.time))` (`e.detail.time` in seconds, `e.detail.ms` in ms, plus `e.detail.waitUntil(promise)` for async frames). `THREE.Clock` is patched deterministically; `window.__hf.seek(ms)` / `window.__piSeek(ms)` are also supported.
   - **Lottie / dotLottie & anime.js v4**: Push paused instances to `window.__hfLottie = [...]` (supports `loop`, hold-last-frame, and dotLottie v2) and `window.__hfAnime = [...]`.
   - **Official `window.__hyperframes` API**: `getVariables()`, `getDeclaredVariableSources()`, `assetUrl(path)`, `pretext`, `fitTextFontSize(...)`, `registerFrameSource(...)`, `createFilmBridge(...)`, `registerRuntimeDataHandler(...)` / `setRuntimeData(...)` / `clearRuntimeData(...)`.
   - **Zero-overhead fast paths**: Pages without VFX/color-grading/motion-blur/audio-fx pay zero startup or per-frame overhead for those features; pure top-only static or segmented captions automatically promote to Tier 1.5 Media3 hardware compositing.
4. **Reuse before hand-building**:
   - Scaffold a new project offline: `pimedia init ./my-video --width 1080 --height 1920 --duration 8s --theme bold`
   - Read bundled craft docs anytime: `pimedia docs list` / `pimedia docs motion`
   - Search the **461 bundled offline** components, blocks, and examples first:
     `pimedia catalog --query "<effect in English>" --json`
   - Install offline in ~25 ms:
     `pimedia add <name> [destDir] --json`
   - Use bundled CSS themes (`pimedia themes` -> `bold.css`, `editorial.css`, `neutral.css`), the 13 bundled `assets/frame-presets/` skins & fonts, and `pimedia shaders` for the 13 bundled WebGL shader transitions.

## Project Layout & Human-AI Studio Collaboration

- **Standard upstream project layout**: Scaffold every new video project with `pimedia init <slug>` (bare slugs automatically land in `<workspace>/videos/<slug>/` with standard `index.html`, `hyperframes.json`, `meta.json`, `compositions/`, and `assets/`). Never dump loose `index.html` files in the workspace root or create parallel `v2`/`v3` duplicate folders when iterating on an existing project.
- **In-place iteration & catch-up**: Whenever you receive Studio editor context or continue editing an existing project, run `pimedia catch-up <projectDir> --json` (or `pimedia history <projectDir> --since-agent --json`) before editing so you respect all manual timeline cuts, text edits, keyframes, and color tweaks made in Studio.
- **Cleanup**: Use `pimedia clean <projectDir> [--dry-run] [--snapshots]` to sweep regenerable caches without touching source files or `renders/`.

## Build, Verify & Render Workflow

1. **Lint, Inspect & Check**: `pimedia lint <projectDir>` runs official bundled `@hyperframes/lint` 100% offline; `pimedia info <projectDir>` summarizes clips/timings (resolving relative `data-start`); `studio` with `action: "check"` (or `pimedia check <projectDir>`) validates HTML, assets, duration, render tier (`tier0_passthrough` / `tier1_media3_hardware` / `tier2_hyperframes_oes`), official `@hyperframes/lint` rules, and upstream Blink visual audits (layout/overlap, WCAG contrast, blank-span, and frozen-motion).
2. **Visual still verification**: `studio` with `action: "still"` at key `timeMs` timestamps, or batch multiple timestamps via `pimedia still <projectDir> --at 0.5s,1.5s,3.0s -o stills/` — inspect the rendered PNGs before encoding the full video.
3. **Fast preview**: `studio` with `action: "preview"` (or `pimedia preview <projectDir>`) for a fast 720p hardware MP4 preview.
4. **Final hardware render**: `studio` with `action: "render"` (or `pimedia render <projectDir> -o out.mp4`) — supports `quality: "fast"|"balanced"|"high"`, `targetSizeMb` (`--target-size-mb`), `vars` (`--vars`), `verifyFrames: [500, 3000, 7000]`, and `saveToGallery: true`.
5. **PDF decks / posters**: `studio` with `action: "pdf"` (or `pimedia pdf <htmlPath> -o deck.pdf`).

## Official Craft References & Companion Skills (Bundled Locally)

| Topic | Reference File / Skill |
| --- | --- |
| Format, scenes, attributes, media | `references/format.md` |
| Runtimes: GSAP, CSS, WAAPI, SMIL, Lottie, anime.js, Three.js, D3, `hf-seek` | `references/runtimes.md` |
| Motion: eases, `wiggle()`, titles, cuts, punch-ins, speed ramps, motion blur | `references/motion.md` |
| Look, palette, typography, reference matching | `references/look.md` |
| Real places/maps, websites, kinetic type | `references/film.md` |
| Captions & overlays over talking heads | `references/captions.md`, `references/overlays.md` |
| Sound design, Web Audio FX & pacing | `references/sound.md`, `/media-audio-sfx` |
| Story, spec, storyboard & review checklists | `references/story.md`, `references/spec.md`, `references/storyboard.md`, `references/review.md` |
| Path tracing & WebGL/3D heavy shaders | `references/path-tracing.md` |
| Video types (launch, explainer, data, music, vertical, 3D, character) | `references/types/*.md` |
| Official CSS themes & theme contract | `themes/CONTRACT.md`, `themes/{bold,editorial,neutral}.css` |
| 13 bundled frame presets & caption skins | `assets/frame-presets/*` |
| Interactive slideshows / presentation decks | `/slideshow` |
| Porting Remotion / Lottie / Three.js / p5.js projects | `/remotion-to-hyperframes` |
| Recreating a reference video frame by frame | `/reverse-any-video` |
