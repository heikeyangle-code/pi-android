---
name: media-audio-sfx
description: Local sound effects (19 bundled offline MP3s), BGM & voiceover mixing, auto-ducking & explicit duckWindows, loudness analysis (ITU-R BS.1770-5 LUFS / BPM / beats), and HyperFrames CSS/SVG visual look recipes on Pi Android.
---

# Audio, SFX, Mixing & Visual Styling (Local On-Device)

Everything here runs **100% locally on Android** via `media_library`, `studio`, and `pimedia` — no cloud login, no credits, no paid API required.

## 1. 19 Bundled Offline Sound Effects (SFX)

List all bundled MP3s or resolve their exact filesystem path on either Ubuntu PRoot or Termux:

```bash
pimedia sfx list
pimedia sfx path whoosh-cinematic
```

Included effects (`assets/sfx/manifest.json`):
- **Transitions & Impacts**: `whoosh`, `whoosh-short`, `whoosh-cinematic`, `impact-bass-1`, `impact-bass-2`, `riser`
- **UI & Micro-interactions**: `click`, `click-soft`, `key-press`, `typing`, `pop`, `ping`, `chime`, `notification`, `sparkle`, `error`
- **Glitch**: `glitch-1`, `glitch-2`, `glitch-3`

Place directly inside HyperFrames HTML (`<audio src="<resolved-path>" data-start="1.2s" data-volume="0.6">`) or Media3 Timeline JSON `audioTracks`.

## 2. Audio Analysis & Media3 Hardware Mixing (Loudness, Beats, Ducking)

Use `media_library` `action: "analyze_audio"` (or `pimedia media analyze-audio <path>`):
- Measures ITU-R BS.1770-5 integrated LUFS, LRA, 4x oversampled True-Peak (dBTP), speech/silence intervals (music-aware VAD), waveform peaks, and Spectral-Flux BPM + beat timestamps.
- Feed detected `beats` into cut timing or beat-synced HyperFrames blocks.
- On BGM tracks in `studio`, use `autoDuck: true` or pass explicit `duckWindows: [[startMs, endMs], ...]` (directly from `analyze_audio` `speechRanges`) so Media3's native PCM audio processor smoothly ducks music under dialogue.

## 3. Visual Looks & Treatments (Standard Web in HyperFrames)

- Do **not** rely on proprietary video-editor grading shaders — compose visual looks (warm/cool tones, duotone, film grain, halftone, CRT, vignettes, soft glow, masks, reveals, captions) directly inside HyperFrames HTML using standard CSS `filter` / `clip-path` / `mask-image` (supported directly on `<video>` as well as HTML elements), translucent radial-gradient overlays, SVG `<filter>` / `<feColorMatrix>`, Canvas, or WebGL shaders. (Note: `mix-blend-mode` and `backdrop-filter` only blend HTML/Canvas layers with each other, not against hardware `<video>` layers — for grading `<video>`, apply CSS `filter` directly on `<video>` and translucent RGBA overlays on top.)
- Consult the bundled craft references below for design ratios, contrast balance, and pacing.

## Bundled Craft References

- `audio/references/sfx.md` — SFX spotting, timing, and layering levels
- `audio/references/bgm.md` — Music pacing, looping, and fade curves
- `audio/references/captions/authoring.md`, `motion.md`, `transcript-handling.md` — Caption design & timing
- `references/audio.md` / `references/mixing.md` — Gain staging, ducking, and multi-track balance
- `references/grading.md` / `references/media-treatments.md` / `references/media-treatment-recipes.md` — Visual styling concepts & treatment design notes
