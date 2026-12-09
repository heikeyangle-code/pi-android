---
name: media-audio-sfx
description: Local sound effects (19 bundled offline MP3s), BGM & voiceover mixing, auto-ducking, loudness analysis (ITU-R BS.1770-5 LUFS / BPM / beats), color grading, and media treatment recipes on Pi Android.
---

# Audio, SFX, Mixing & Visual Grading (Local On-Device)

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

Place directly inside HyperFrames HTML (`<audio src="<resolved-path>" data-start="1.2s" data-volume="0.6">`) or Timeline JSON `audioTracks`.

## 2. Audio Analysis (Loudness, Beats, Speech/Silence)

Use `media_library` `action: "analyze_audio"` (or `pimedia media analyze-audio <path>`):
- Measures ITU-R BS.1770-5 integrated LUFS, LRA, 4x oversampled True-Peak (dBTP), speech/silence intervals (music-aware VAD), waveform peaks, and Spectral-Flux BPM + beat timestamps.
- Feed detected `beats` into cut timing or beat-synced HyperFrames blocks, and use `autoDuck: true` on BGM tracks in `studio` to automatically dip music under dialogue.

## 3. Color Grading & Media Treatments

- Built-in hardware GL single-pass grading presets in `studio` (`colorGrade` or HTML `data-grade`):
  `cinema`, `warm`, `cool`, `vivid`, `noir`, `vintage`, or custom `{ exposure, contrast, saturation, warmth, vignette, lutPath }`.
- For creative looks (duotone, film grain, halftone, CRT, soft glow, masks, reveals), consult the bundled craft references below and apply via CSS/SVG/WebGL inside HyperFrames or hardware `studio` grading.

## Bundled Craft References

- `audio/references/sfx.md` — SFX spotting, timing, and layering levels
- `audio/references/bgm.md` — Music pacing, looping, and fade curves
- `audio/references/captions/authoring.md`, `motion.md`, `transcript-handling.md` — Caption design & timing
- `references/audio.md` / `references/mixing.md` — Gain staging, ducking, and multi-track balance
- `references/grading.md` / `references/media-treatments.md` / `references/media-treatment-recipes.md` — Visual grading & treatment recipes
- `luts/index.json` — LUT reference catalog
