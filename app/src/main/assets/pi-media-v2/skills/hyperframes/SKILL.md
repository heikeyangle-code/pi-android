---
name: hyperframes
description: Author and render videos, motion graphics, titles, captions, and edits as standard HyperFrames HTML rendered natively on Android hardware (Media3 Transformer + WebView + MediaCodec).
---

# HyperFrames on Pi Android

Write a standard HTML composition (`index.html`), validate it with `render(action="check")`, inspect keyframes with `render(action="preview")`, and export MP4 with `render(action="video")` (or via `pimedia render` in bash).

## Minimal Composition Template

```html
<!doctype html>
<html>
<head>
  <meta charset="utf-8" />
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    html, body { width: 1080px; height: 1920px; overflow: hidden; background: #000; font-family: sans-serif; }
    .clip { position: absolute; inset: 0; }
    .title {
      position: absolute; left: 8%; right: 8%; bottom: 16%;
      color: #fff; font-size: 64px; font-weight: 700; text-align: center;
      text-shadow: 0 4px 24px rgba(0,0,0,0.6);
      animation: fadeUp 0.6s ease-out both;
    }
    @keyframes fadeUp {
      from { opacity: 0; transform: translateY(32px); }
      to { opacity: 1; transform: translateY(0); }
    }
  </style>
</head>
<body>
  <div id="root" data-composition-id="main" data-width="1080" data-height="1920" data-fps="30" data-duration="10">
    <video id="clip1" class="clip" src="assets/clip1.mp4" data-start="0" data-duration="5" data-trim-start="2" data-has-audio="true"></video>
    <video id="clip2" class="clip" src="assets/clip2.mp4" data-start="5" data-duration="5" data-has-audio="true"></video>
    <audio id="bgm" src="assets/music.mp3" data-start="0" data-duration="10" data-volume="0.35" data-loop="true"></audio>
    <div id="title1" class="clip" data-start="0.5" data-duration="3.5"><div class="title">Hello Android</div></div>
  </div>
</body>
</html>
```

## Contract Rules (Validated by `render check`)

1. **Root attributes**: Put `data-composition-id`, `data-width`, `data-height`, `data-fps`, and `data-duration` (in **seconds**) on the root container.
2. **Timed clips**: Every timed element uses `class="clip"`, `data-start`, and `data-duration` (seconds). It is visible over `[start, start + duration)`.
3. **Media rules**:
   - Never call `.play()`, `.pause()`, or `.currentTime = ...` in JS; the native Media3 engine owns footage playback.
   - `<video>` keeps its audio only when `data-has-audio="true"` is set.
   - Every `<audio>` must have an `id` or it is excluded from the mix.
   - Supports `data-trim-start`, `data-trim-end`, `data-volume` (`0..4`), `data-playback-rate` (`0.1..16`), `data-loop="true"`, and `data-muted="true"`.
   - Never add `crossorigin` to local media tags.
   - Use relative `assets/...` paths (no leading `/`) inside the project folder.
4. **Deterministic animation**:
   - No `Date.now()`, `setTimeout`, or `setInterval`.
   - Use CSS `@keyframes`, Web Animations API (`document.getAnimations()`), GSAP timelines registered at `window.__timelines[id]`, or `window.__hf = { seek(ms) { ... } }`.
   - All four are stepped deterministically by the Android producer at exact constant-frame-rate timestamps.
5. **4-Tier V4 Hardware Fast Paths** (all unified through Media3 1.11 + `DefaultAudioMixer` — pure HTML + `<audio>` preserves full multi-track audio!):
   - **Tier 0 (Smart GOP Passthrough, 0.1–0.5s)**: 4-check stream probe + Media3 smart trim optimization when cutting/concatenating compatible `<video>` streams with no HTML overlays.
   - **Tier 1 (GPU Matrix + Static-HTML Promotion)**: Static HTML overlays (no `@keyframes`/GSAP/script) paint ONCE into a resident GPU OES texture and composite at 400+ fps alongside single-pass GL color grading and official `LottieOverlay`.
   - **Tier 2 (VSYNC-Free RenderNode)**: API 29+ `HardwareRenderer` + `RenderNode` crisp CJK/Latin subtitles and karaoke highlights directly to GPU OES texture.
   - **Tier 3 (Zero-Copy WebView OES + Parallel Segments)**: Dynamic HTML/CSS/SVG/Canvas/GSAP composites straight from `VirtualDisplay -> SurfaceTexture (OES) -> BaseGlShaderProgram` with zero `ImageReader`/`Bitmap` copies, plus in-pipeline `verifyFrames` self-check snapshots.

## Recommended Work Loop

1. Inspect footage with `media(action="find")` / `media(action="probe")` / `media(action="frames")`.
2. Write `index.html` and place assets in `assets/` (or reference workspace/MediaStore paths).
3. Run `render(action="check", project="...")` and fix all errors.
4. Run `render(action="preview", project="...")` — returns 4 verification keyframes automatically so you can inspect layout/text before full-resolution export.
5. Run `render(action="video", project="...", outputPath="out.mp4", saveToGallery=true)`.

## Official Reference Docs & Bundled Assets

All core HyperFrames specifications, director craft guides, 7 genre playbooks, 13 visual presets, and the 456-item registry index are bundled locally in this skill directory:

- **Core Contract & Technical Specs:**
  - `references/format.md` — Full HTML schema, timing, sub-compositions, variables, media attributes.
  - `references/motion.md` — GSAP / WAAPI determinism, easing curves, `window.__hf.seek(t)`.
  - `references/captions.md` — Subtitle & word-level karaoke caption styling.
  - `references/overlays.md` — Lower-thirds, callouts, badges, and safe margins.
  - `references/path-tracing.md` — SVG path drawing & camera-follow motion.
- **Director Craft & Storyboarding:**
  - `references/story.md`, `references/storyboard.md`, `references/storyboard-format.md`, `references/spec.md`
  - `references/film.md`, `references/look.md`, `references/sound.md`, `references/review.md`
- **Genre Playbooks (`references/types/`):**
  - `3d.md`, `character.md`, `data.md`, `explainer.md`, `launch.md`, `music.md`, `vertical.md`
- **13 Visual Theme Presets (`assets/frame-presets/`):**
  - `biennale-yellow`, `blockframe`, `blue-professional`, `bold-poster`, `broadside`, `capsule`, `cartesian`, `cobalt-grid`, `code-editorial` (with bundled OFL fonts), `coral`, `creative-mode`, `daisy-days`, `editorial-forest` (each contains `FRAME.md`, `caption-skin.html`, `frame-showcase.html`).
- **456-Item Registry Index (`registry.json`):**
  - Run `pimedia registry search "<query>"` (or `pimedia catalog --query "<query>"`) and `pimedia registry add <name> [dir]` (or `pimedia add <name>`).
- **Companion Skills (load on demand):**
  - `hyperframes-registry`, `media-audio-sfx` (20 bundled offline SFX MP3s + mixing/grading), `slideshow`, `reverse-any-video`, `style-sampling`, `android-media`.
