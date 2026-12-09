---
name: android-media
description: Pi Android native MediaStore gallery inspection, frame/strip/scene/audio analysis, EXIF/XMP editing, and 4-Tier zero-copy Media3 + HyperFrames hardware video Studio (`media_library`, `studio`, and `pimedia` CLI).
---

# Pi Android Native Media & Studio (V4)

You have two native hardware-accelerated tools plus the `pimedia` CLI (installed on `PATH` in both Ubuntu PRoot and Termux):

## 1. `media_library` — Zero-Dependency Gallery, Inspection & Analysis
All actions work on MediaStore `content://` URIs, `/sdcard/...`, `~/...`, and workspace-relative paths:
- `list` — Query photos/videos/audio with SQL filters (`kind`, `album`, `query`, `minDurationMs`, `maxDurationMs`, `minWidth`, `afterSec`, `beforeSec`, `sortBy`, `limit`). Pass `limit: 0` for all matches.
- `albums` — List gallery folders with item counts.
- `inspect` (alias `probe`) — Exact resolution, fps, codec, bitrate, duration, rotation, color transfer, audio sample rate, and EXIF/XMP metadata (single or batch `sources`).
- `frames` — Extract exact or keyframe still PNG/JPEG frames from videos **or** static images (`timestampsMs`, `count`, `exact: true`).
- `strip` — Generate a balanced timestamped timeline contact strip (`buckets`, `columns`, `beatAligned`, `outputDir`).
- `contact_sheet` — Build a multi-source visual overview sheet (`sources`, `framesPerSource`, `columns`).
- `scene_cuts` — HSV Bhattacharyya shot boundary & flash-rejected cut detection with optional contact sheet.
- `scan` — Hardware GPU brightness/motion/sharpness curve over a video (optional `region: { x, y, w, h }` in either normalized `[0..1]` or pixel coordinates).
- `analyze_audio` — ITU-R BS.1770-5 LUFS loudness, 4x True-Peak, VAD silence/speech intervals, waveform peaks, and Spectral-Flux BPM/beats.
- `exif` — Read, update (with full UTF-8/CJK/Emoji XMP support on JPEG/PNG/WebP), or strip metadata.
- `import` / `save` — Copy gallery items into workspace or export finished renders back into Android Gallery (`album`).

## 2. `studio` — 4-Tier Zero-Copy Hardware Video Engine
Unified engine for **both** HyperFrames HTML/CSS/SVG/WebGL projects **and** declarative Timeline JSON:
- `check` — Lint & plan a project: validates assets/schema, runs 4-check passthrough probe, reports chosen render tier (`tier0_passthrough` / `tier1_gpu_matrix` / `tier2_render_node` / `tier3_zero_copy_webview`) and cache status.
- `still` — Capture a crisp PNG/JPEG frame at any `timeMs` (e.g. visual verification without full encode).
- `preview` — Render a fast draft MP4 or create a live `.pi-studio.json` CompositionPlayer draft.
- `render` — Full hardware-accelerated MP4/WebM/fMP4/M4A/WAV export with optional `verifyFrames` (in-pipeline frame capture) and `saveToGallery: true`.
  - **Tier 0 (`tier0_passthrough`)**: Lossless stream copy / smart GOP trim when codecs, resolution, rotation, and HDR match.
  - **Tier 1 (`tier1_gpu_matrix`)**: Hardware Media3 transcode + single-pass GL color grading / transitions / Lottie + static-HTML GPU texture promotion.
  - **Tier 2 (`tier2_render_node`)**: VSYNC-free HardwareRenderer/RenderNode subtitles & karaoke overlays.
  - **Tier 3 (`tier3_zero_copy_webview`)**: Deterministic zero-copy OES WebView overlay supporting GSAP, CSS animations, WAAPI, `hf-seek`, `window.__hfLottie`, `window.__hfAnime`, Three.js, Canvas & WebGL.
- `pdf` — Export an HTML page or multi-slide deck cleanly to PDF.
- `cache_clear` — Clear the 180 MB content-addressed segment cache.

## 3. `pimedia` CLI (Ubuntu & Termux)
Run directly from bash for scripting, offline HyperFrames registry lookup, and asset installation:
- `pimedia catalog --query "<intent>" [--tag <tag>] [--type component|block|example] --json`
- `pimedia add <name> [destDir] --json` — Installs any of the **456 bundled offline** components/blocks/examples in ~25 ms (no internet required).
- `pimedia themes` / `pimedia theme <bold|editorial|neutral> [destDir]`
- `pimedia sfx list` / `pimedia sfx path <name>` — 19 bundled offline MP3 sound effects.
- `pimedia check|still|preview|render|pdf <projectDir|index.html|timeline.json>`
- `pimedia media list|albums|probe|frames|strip|contact-sheet|scene-cuts|scan|analyze-audio|exif|import|save`

## Related Skills
- `/hyperframes` — Authoring deterministic HTML/CSS/GSAP/Canvas/WebGL videos, craft & review guides, frame presets, themes, runtimes.
- `/hyperframes-registry` — Searching & wiring the 456 bundled offline HyperFrames blocks, components, and examples.
- `/media-audio-sfx` — 19 bundled offline SFX, BGM/mixing/ducking, color grading, and media treatment recipes.
- `/reverse-any-video` — Frame-by-frame analysis and recreation of reference videos using `media_library` + `studio`.
