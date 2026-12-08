---
name: media-audio-sfx
description: Offline sound effects library (20 bundled royalty-free MP3 SFX) plus HyperFrames audio mixing, ducking, fade envelopes, BGM, caption authoring, and visual grading/treatment recipes for Android.
---

# Media Audio, SFX & Visual Grading (Pi Android)

Use this skill whenever a video needs sound design (whooshes, clicks, impacts, risers, chimes, glitches), BGM mixing with voiceover ducking, word-level caption styling, or CSS/canvas color grading and media treatments.

## 1. 20 Bundled Offline SFX (Ready to Use Immediately)

All 20 royalty-free MP3 files are stored locally right beside this skill under `assets/sfx/` (see `assets/sfx/manifest.json` for descriptions and durations):

- **Transitions / Movement:** `whoosh.mp3`, `whoosh-short.mp3`, `whoosh-cinematic.mp3`, `riser.mp3`
- **Impacts / Accents:** `impact-bass-1.mp3`, `impact-bass-2.mp3`, `pop.mp3`, `chime.mp3`, `sparkle.mp3`
- **UI / Tech:** `click.mp3`, `click-soft.mp3`, `key-press.mp3`, `typing.mp3`, `ping.mp3`, `notification.mp3`, `error.mp3`
- **Glitch:** `glitch-1.mp3`, `glitch-2.mp3`, `glitch-3.mp3`

Copy needed MP3s into your project's `assets/` folder (or reference them directly by relative path) and mount them as standard HyperFrames `<audio>` elements:

```html
<audio src="assets/whoosh-short.mp3" data-start="1.8" data-duration="0.6" data-volume="0.65"></audio>
<audio src="assets/bgm.mp3" data-start="0" data-duration="15" data-volume="0.22" data-fade-in="1.2" data-fade-out="2.0"></audio>
```

Our native Media3 audio mixer renders `data-start`, `data-duration`, `data-media-start`, `data-volume`, `data-fade-in`, and `data-fade-out` natively in hardware-accelerated PCM-16.

## 2. Reference Guides (Read On Demand)

- `audio/references/sfx.md` — When and how to place SFX beats without cluttering speech.
- `audio/references/bgm.md` — Music pacing, volume levels, and fade-in/out curves.
- `references/mixing.md` — Voiceover vs. BGM vs. SFX gain staging and ducking targets.
- `audio/references/captions/authoring.md`, `motion.md`, `transcript-handling.md` — Word-by-word caption timing, line breaks, and highlight motion.
- `references/grading.md`, `references/media-treatments.md`, `references/media-treatment-recipes.md`, `luts/index.json` — Color grading, film grain, halation, vignette, and CSS/SVG visual treatments.
