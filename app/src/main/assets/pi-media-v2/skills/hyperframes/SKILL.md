---
name: hyperframes
description: Author and render deterministic HTML/CSS/SVG/GSAP/Lottie/Canvas/WebGL videos on Pi Android's 4-Tier Zero-Copy Hardware Studio Engine (`studio` tool and `pimedia` CLI). Includes official HyperFrames craft docs, runtimes guide, 13 frame presets, 3 CSS themes, and 456 bundled offline registry components/blocks/examples.
---

# HyperFrames on Pi Android Studio (V4)

HyperFrames turns a single deterministic `index.html` composition into a frame-accurate hardware-encoded video. On Pi Android, **there is no desktop Framey app, no cloud login, and no telemetry** — everything runs locally on-device through the `studio` tool (or `pimedia` CLI) backed by Media3 1.11 + Zero-Copy GLES/WebView.

## Authoring Contract (Deterministic & Seek-Driven)

1. **Root composition attributes** on `<div data-composition-id="root" data-width="1080" data-height="1920" data-fps="30" data-duration="10s">`:
   - Set explicit `data-width`, `data-height`, `data-fps`, and `data-duration` (seconds like `8s` or ms like `8000ms`).
   - Use optional `data-grade="cinema|warm|cool|vivid|noir|vintage"` or `data-bg="#0A0A0C"`.
2. **Real media layers (`<video>` and `<audio>`)**:
   - Place `<video src="..." data-start="0s" data-in="1s" data-out="5s" data-playback-rate="1.0" data-volume="1.0">` and `<audio src="..." data-start="0s" data-duration="10s" data-volume="0.5" data-fade-in="400ms" data-fade-out="600ms" data-auto-duck="true" loop>`.
   - Both `<video>` and `<audio>` tracks are always extracted into the native Media3 hardware audio/video pipeline — audio is NEVER dropped when HTML graphics are overlaid.
   - Local relative files, `/sdcard/...`, workspace paths, and `content://` MediaStore URIs all work.
3. **Deterministic animation protocols (no `requestAnimationFrame` clock loops!)**:
   Pi Studio seeks every frame deterministically via all official HyperFrames hooks:
   - **GSAP**: `window.gsap.globalTimeline` and `window.__timelines` map are paused and seeked to exact seconds.
   - **CSS `@keyframes` / Web Animations API**: `document.getAnimations()` are paused and seeked to exact milliseconds.
   - **Custom Canvas / Three.js / WebGL / Generative**: Listen to `window.addEventListener("hf-seek", (e) => renderAt(e.detail.time))` (`e.detail.time` in seconds, `e.detail.ms` in ms). Also supports `window.__hf.seek(ms)` / `window.__piSeek(ms)`.
   - **Lottie / dotLottie**: Push paused instances to `window.__hfLottie = [...]`.
   - **anime.js v4**: Push paused instances to `window.__hfAnime = [...]`.
   - **Static HTML overlays**: Pages with NO scripts/animations (or `data-static="true"`) are automatically promoted to **Tier 1 GPU Matrix** (painted once to a resident GPU texture, composited at full hardware speed with zero per-frame WebView redraw!).
4. **Reuse before hand-building**:
   - Search the **456 bundled offline** components, blocks, and examples first:
     `pimedia catalog --query "<effect in English>" --json`
   - Install offline in ~25 ms:
     `pimedia add <name> [destDir] --json`
   - Use bundled CSS themes (`pimedia themes` -> `bold.css`, `editorial.css`, `neutral.css`) and the 13 bundled `assets/frame-presets/` skins & fonts.

## Build, Verify & Render Workflow

1. **Check**: `studio` with `action: "check"` (or `pimedia check <projectDir>`) — validates HTML, assets, duration, passthrough eligibility, and render tier.
2. **Visual still verification**: `studio` with `action: "still"` at key `timeMs` timestamps (or `pimedia still <projectDir> --at 1000 -o frame.png`) — inspect the rendered PNGs before encoding the full video.
3. **Fast preview**: `studio` with `action: "preview"` (or `pimedia preview <projectDir>`) for quick draft MP4 or live `.pi-studio.json` playback.
4. **Final hardware render**: `studio` with `action: "render"` (or `pimedia render <projectDir> -o out.mp4`) — supports `quality: "fast"|"balanced"|"high"`, `targetSizeMb`, `verifyFrames: [500, 3000, 7000]`, and `saveToGallery: true`.
5. **PDF decks / posters**: `studio` with `action: "pdf"` (or `pimedia pdf <htmlPath> -o deck.pdf`).

## Official Craft References (Bundled Locally)

| Topic | Reference File |
| --- | --- |
| Format, scenes, attributes, media | `references/format.md` |
| Runtimes: GSAP, CSS, WAAPI, Lottie, anime.js, Three.js, `hf-seek` | `references/runtimes.md` |
| Motion: eases, titles, cuts, punch-ins, speed ramps | `references/motion.md` |
| Look, palette, typography, reference matching | `references/look.md` |
| Real places/maps, websites, kinetic type | `references/film.md` |
| Captions & overlays over talking heads | `references/captions.md`, `references/overlays.md` |
| Sound design & pacing | `references/sound.md` |
| Story, spec, storyboard & review checklists | `references/story.md`, `references/spec.md`, `references/storyboard.md`, `references/review.md` |
| Path tracing & WebGL/3D heavy shaders | `references/path-tracing.md` |
| Video types (launch, explainer, data, music, vertical, 3D, character) | `references/types/*.md` |
| Official CSS themes & theme contract | `themes/CONTRACT.md`, `themes/{bold,editorial,neutral}.css` |
| 13 bundled frame presets & caption skins | `assets/frame-presets/*` |
