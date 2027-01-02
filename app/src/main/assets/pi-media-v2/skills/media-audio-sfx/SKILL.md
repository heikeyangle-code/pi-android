---
name: media-audio-sfx
description: Local media, sound effects, music, voiceover, beats, loudness, audio mixing/FX chains, colour grading and real-time video treatments for HyperFrames on Pi Android. Also for footage that looks dark, flat or dull, or should be stylized or hidden.
---

# Media in HyperFrames

Media lands as a local project file under `assets/`; renders never fetch from the network. On Pi Android, all media discovery, sound effects, beat/loudness analysis, colour grading (`hf-color-grading.js`), visual treatments (`hf-vfx.js`), and 15-effect Web Audio FX chains (`hf-audio-fx.js`) run 100% locally on-device via `pimedia`.

## Where it comes from

| Need | Local tool on Pi Android |
| --- | --- |
| Device photos, videos, audio | `pimedia media find --type <image\|video\|audio> [--query q]` / `pimedia media browse` / `pimedia media import <uri> --out assets/...` |
| Sound effects (`sfx`) | 19 bundled offline MP3s: `pimedia sfx list`, `pimedia sfx path <name>` (copy into `assets/sfx/`), or local audio via `pimedia media find --type audio` |
| Music (`bgm`) & Voiceover (`voice`) | User-supplied or device audio files (`pimedia media find --type audio`), copied into `assets/` |
| Beats, BPM, speech & loudness | `pimedia beats <file> --json` / `pimedia audio <file> --json` |
| Scene cuts & exact frames | `pimedia measure cuts <video>` / `pimedia measure frames <video> --range a,b --every 0.5s` |
| Grades, LUTs, looks & VFX | HTML `data-color-grading` / `--hf-color-grading-*` and `data-vfx-chain` attributes (rendered by bundled `hf-color-grading.js` / `hf-vfx.js`) |
| Audio mixing, ducking & FX chains | `<audio>` `data-volume`, `data-fade-in`/`data-fade-out`, `data-auto-duck="true"`/`data-duck-windows`, `data-fx-chain` (15 Web Audio effects), and `<hf-audio-group>` buses (`hf-audio-fx.js`) |
| Cutouts & logos | Pre-cut transparent PNG/WebM assets or real brand assets in `assets/` (never redraw real logos by hand) |

## Looks on real footage

Feedback that footage is dark, flat or dull, should feel retro or printed, needs a face hidden, or needs a reveal is media intent. Inspect the real `<img>`/`<video>`, pick one intent, and follow `references/media-treatments.md` and `references/grading.md`; author `data-color-grading` / `data-vfx-chain` attributes directly in HTML, never a CSS filter stand-in.

## Offer once, never add silently

Scan a piece you build or review once for concrete gaps (on-screen text with no voiceover, emoji standing in for icons, placeholder images, silent cuts, 10 s+ with no music, a colour cast) and offer the fixes in one ask. No signal, no suggestion; respect "leave it".

## Where to look

| Task | Read |
| --- | --- |
| Grading, LUTs, colour attributes | `references/grading.md` |
| Voiceover, music, sound effects, captions | `references/audio.md` |
| Bundled SFX catalog & cue craft | `audio/references/sfx.md` |
| Music pacing & beat sync | `audio/references/bgm.md` |
| Transcription & offline ASR (`sherpa-onnx` + `SenseVoice-Small`) | `audio/references/transcribe.md` |
| Caption timing & authoring | `audio/references/captions/authoring.md` |
| Treatments, realtime effects, overlays, reveals | `references/media-treatments.md` |
| Treatment recipes | `references/media-treatment-recipes.md` |
| Fades, gain, ducking, automation, 15 audio FX, buses | `references/mixing.md` |
