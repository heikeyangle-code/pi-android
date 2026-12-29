---
name: hyperframes
description: Author and render deterministic HTML/CSS/SVG/GSAP/Lottie/Canvas/WebGL videos on Pi Android's 3-Tier Media3 Hardware + HyperFrames Studio (`studio` tool and `pimedia` CLI). Includes official HyperFrames craft docs, runtimes guide, 13 frame presets, 3 CSS themes, 13 GLSL shader transitions, and 461 bundled offline registry components/blocks/examples.
---

# HyperFrames on Pi Android Studio

HyperFrames turns a single deterministic `index.html` composition into a frame-accurate hardware-encoded video. On Pi Android, **there is no desktop Framey app, no cloud login, and no telemetry** — Media3 handles hardware `<video>` decode, multi-track `<audio>` mixing, and `MediaCodec` encoding while HyperFrames owns all visual layout, typography, captions, transitions, color styling, and motion through a zero-copy system WebView OES overlay.

## Scope on Pi Android (What Was Ported / When to Use Studio)

Upstream HyperFrames (heygen-com/hyperframes) is an HTML-native AI video editor: `index.html` root composition + sub-compositions, `class="clip"` with `data-start` / `data-duration` / `data-track-index`, GSAP/CSS/Lottie/Three.js/WAAPI timelines, headless-Chrome + FFmpeg render, a catalog of ~450 blocks, a desktop Studio app, and 10 skills (`hyperframes`, `hyperframes-cli`, `hyperframes-registry`, `media-use`, `reverse-any-video`, `style-sampling`, `figma`, `slideshow`, …).

Ported into this App (`studio` tool + `pimedia` CLI):
- the HTML→video render contract (Media3 hardware decode/encode + WebView OES overlay, 3 tiers), flat `clips`/`audioTracks`/effects/audioEffects timelines, the 461-item offline registry (`pimedia catalog/add`), 3 CSS themes, 13 frame presets, 13 WebGL shader transitions, and the craft docs under `references/`.
- Not ported: desktop Studio app, cloud render / Lambda, usage/credits, `doctor`/`memory`/`history`/`timeline`/`snapshot --review` CLI workflow, `media-use` (HeyGen generation), `figma`, `slideshow`, `style-sampling`, `reverse-any-video` rebuild pipeline.

When to use `studio` on Pi Android:
- A standalone **HyperFrames composition** (`index.html`): motion graphics, kinetic captions, charts/maps, title cards, WebGL transitions, overlays — rendered straight to MP4.
- A **flat clip/audio timeline** in JSON (`clips`, `audioTracks`, `effects`, `audioEffects`) when no film project is needed.
- When the user explicitly asks for HyperFrames or one of the 461 catalog blocks.

When to use `film` instead:
- Any **multi-track editable film project** the user keeps in the Director Console (`film.html` + `.openfilm/`): several tracks, HTML layers above/between/below video, subtitles, grading, audio mix/DSP, locks, history/undo, NLE export (PR/达芬奇/FCPXML/OTIO/剪映), AI review via `look`/`probe`/`diff`.
- A HyperFrames page can be embedded in a film as a `page` clip: expose `window.film.frame(t)` (plus optional `duration`, `width`, `height`) and reference the HTML file in `film.html`.
- If the user will keep editing the result in the App, prefer `film`; if they want one HTML-composed video file out of a standalone composition, `studio` is right.

## Authoring Contract (Deterministic & Seek-Driven)

1. **Root composition attributes** on `<div data-composition-id="root" data-width="1080" data-height="1920" data-fps="30" data-duration="10s">`:
   - Set explicit `data-width`, `data-height`, `data-fps`, and `data-duration` (seconds like `8s` or ms like `8000ms`), plus optional `data-bg="#0A0A0C"`.
   - Build all color looks, vignettes, grain, captions, transitions, and Lottie motion directly in HTML/CSS/SVG/WebGL (e.g. CSS `filter`, 2D/3D `transform`, `clip-path`, `border-radius`, `mask-image`, SVG filters, GSAP, `window.__hfLottie`, or `<script src="/pi-runtime/shader-transitions.js"></script>` for upstream's 13 WebGL transitions via `window.HyperFramesShaderTransitions`). Note: `mix-blend-mode` and `backdrop-filter` work between HTML/SVG/Canvas layers inside the WebView, but do NOT blend HTML against underlying hardware `<video>` frames or across overlapping `<video>` layers.
2. **Real media layers (`<video>` and `<audio>`)**:
   - Place `<video src="..." data-start="0s" data-in="1s" data-out="5s" data-playback-rate="1.0" data-volume="1.0">` (also supports `data-media-start`) and `<audio src="..." data-start="0s" data-duration="10s" data-volume="0.5" data-fade-in="400ms" data-fade-out="600ms" data-auto-duck="true" loop>`. Keep `data-volume` between `0` and `3.98` (`1.0 = 0 dB`, `3.98 = +12 dB`).
   - Both `<video>` and `<audio>` tracks are always extracted into the native Media3 hardware audio/video pipeline — audio is NEVER dropped when HTML graphics are overlaid.
   - **CSS effects on `<video>`, multi-`<video>` stacking & transparent HTML overlays**: In Tier 2 (`tier2_hyperframes_oes`), Media3 hardware-decodes `<video>` while the GPU video-DOM bridge extracts CSS 2D/3D `transform` (including `perspective`, `rotateX/Y/Z`, `translateZ`, `transform-origin`), `filter` (`brightness`/`contrast`/`saturate`/`grayscale`/`sepia`/`hue-rotate`/`invert`/`opacity` + true 2-pass separable Gaussian `blur` up to 256px), 3D-projective `clip-path` (`inset`/`xywh`/`rect`/`circle`/`ellipse`/`polygon` <= 16 verts), elliptical `border-radius`, `object-fit`, `opacity`, and element-local multi-stop gradient `mask-image` (`linear`/`radial`/`conic-gradient`, up to 4 stops) directly from `<video>` and its ancestors — including **overlapping multi-`<video>` alpha compositing** (PiP, split-screen, circular reveals, 3D cards over background video; order tracks with `data-z` or CSS `z-index`). The HTML overlay composites on top of all video tracks with guaranteed per-pixel ARGB alpha; set `background: transparent` on `html`, `body`, and `[data-composition-id]`. You can also omit `<video>` from the HTML and pass Tier 1 `clips` (plus `audioTracks`/`effects`/`audioEffects`) alongside `htmlPath`/`html` in the same `studio` spec for one-pass rendering. Architectural limits: HTML always composites *above* `<video>` (cannot sit behind `<video>`), and `mix-blend-mode` / `backdrop-filter` do not blend against hardware `<video>` layers (use alpha opacity, `clip-path`, or gradient `mask-image` instead).
   - Local relative files, `/sdcard/...`, workspace paths, and `content://` MediaStore URIs all work. Prefer local/offline scripts over `https://` CDN links so mobile renders never stall on flaky networks.
3. **Deterministic animation protocols (no `requestAnimationFrame` clock loops!)**:
   Pi Studio waits for `document.fonts.ready`, `<img>` decoding, and `window.__hf.buildReady` before frame 0, then seeks every frame deterministically via all official HyperFrames hooks:
   - **GSAP**: `window.gsap.globalTimeline` and `window.__timelines` map are paused and seeked to exact seconds.
   - **CSS `@keyframes` / Web Animations API**: `document.getAnimations()` are paused and seeked to exact milliseconds.
   - **Custom Canvas / Three.js / WebGL / Generative**: Listen to `window.addEventListener("hf-seek", (e) => renderAt(e.detail.time))` (`e.detail.time` in seconds, `e.detail.ms` in ms, plus `e.detail.waitUntil(promise)` for async frames). Also supports `window.__hf.seek(ms)` / `window.__piSeek(ms)`.
   - **Lottie / dotLottie**: Push paused instances to `window.__hfLottie = [...]`.
   - **anime.js v4**: Push paused instances to `window.__hfAnime = [...]`.
   - **Runtime helpers**: `window.__hyperframes.getVariables()` reads injected `--vars` / `vars` values, and `window.__hyperframes.fitTextFontSize(text, { fontFamily, fontWeight, maxWidth, baseFontSize, minFontSize })` auto-fits headline/caption text to prevent clipping.
   - **Static HTML overlays**: Pages with NO scripts/animations (or `data-static="true"`) paint once into the OES surface and skip per-frame WebView redraws automatically.
4. **Reuse before hand-building**:
   - Scaffold a new project offline: `pimedia init ./my-video --width 1080 --height 1920 --duration 8s --theme bold`
   - Read bundled craft docs anytime: `pimedia docs list` / `pimedia docs motion`
   - Search the **461 bundled offline** components, blocks, and examples first:
     `pimedia catalog --query "<effect in English>" --json`
   - Install offline in ~25 ms:
     `pimedia add <name> [destDir] --json`
   - Use bundled CSS themes (`pimedia themes` -> `bold.css`, `editorial.css`, `neutral.css`), the 13 bundled `assets/frame-presets/` skins & fonts, and `pimedia shaders` for the 13 bundled WebGL shader transitions.

## Build, Verify & Render Workflow

1. **Inspect & Check**: `pimedia info <projectDir>` summarizes clips/timings; `studio` with `action: "check"` (or `pimedia check <projectDir>`) validates HTML, assets, duration, render tier (`tier0_passthrough` / `tier1_media3_hardware` / `tier2_hyperframes_oes`), and runs upstream Blink audits (layout/overlap, WCAG contrast, blank-span, and frozen-motion).
2. **Visual still verification**: `studio` with `action: "still"` at key `timeMs` timestamps, or batch multiple timestamps via `pimedia still <projectDir> --at 0.5s,1.5s,3.0s -o stills/` — inspect the rendered PNGs before encoding the full video.
3. **Fast preview**: `studio` with `action: "preview"` (or `pimedia preview <projectDir>`) for a fast 720p hardware MP4 preview.
4. **Final hardware render**: `studio` with `action: "render"` (or `pimedia render <projectDir> -o out.mp4`) — supports `quality: "fast"|"balanced"|"high"`, `targetSizeMb` (`--target-size-mb`), `vars` (`--vars`), `verifyFrames: [500, 3000, 7000]`, and `saveToGallery: true`.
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
