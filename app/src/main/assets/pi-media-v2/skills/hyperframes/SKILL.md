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
5. **Fast paths**:
   - **Passthrough (near-instant, zero re-encode)**: Pure `<video>` cut/concat with no HTML overlay elements, no speed/volume change, and no extra `<audio>` track.
   - **Hybrid Media3**: Real `<video>`/`<audio>` runs on Android Media3 hardware while HTML titles/captions/SVG/Canvas composite on top via transparent GPU WebView.
   - **HTML-only**: Pure motion graphics / Canvas / WebGL / SVG runs on hardware WebView + `MediaCodec` (H.264 / HEVC) with static-frame deduplication.

## Recommended Work Loop

1. Inspect footage with `media(action="find")` / `media(action="probe")` / `media(action="frames")`.
2. Write `index.html` and place assets in `assets/` (or reference workspace/MediaStore paths).
3. Run `render(action="check", project="...")` and fix all errors.
4. Run `render(action="preview", project="...")` — returns 4 verification keyframes automatically so you can inspect layout/text before full-resolution export.
5. Run `render(action="video", project="...", outputPath="out.mp4", saveToGallery=true)`.

## Official Reference Docs (Bundled)
- `references/format.md` — full composition format, `data-composition-src` `<template>` scenes, variables (`data-var-text`/`data-var-src`), relative `data-start="id + 0.5"`, `data-media-start`, `data-fade-in`, `data-hidden`.
- `references/captions.md` — caption timing, safe-box layout, and kinetic word highlights.
- `references/motion.md` — easing curves, punch-ins, speed, and hold patterns.
- `references/overlays.md` — cards, lower-thirds, and callouts over footage.

## Official 456-Component Registry (On-Demand)
- Search offline index (`registry.json`, 456 components/blocks/examples): `pimedia registry search <keyword>`
- Download a component into your project: `pimedia registry add <name> [destDir]`
