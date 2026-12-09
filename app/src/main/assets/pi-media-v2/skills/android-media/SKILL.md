---
name: android-media
description: Dual-system (PRoot Ubuntu + native Termux) reference for Pi Android v4 zero-dependency gallery/analyzer tools, 4-tier hardware Studio engine, and pimedia CLI.
---

# Pi Android Media v4 & `pimedia` CLI Reference

Both PRoot Ubuntu (`/usr/local/bin/pimedia`) and native Termux (`$PREFIX/bin/pimedia`) share the same Android hardware bridge (`127.0.0.1`). All gallery, frame extraction, timeline strip, scene cut, video scan, and audio analysis tools run **100% offline with zero external model dependencies**.

## Gallery & Analysis CLI (`pimedia media ...`)

```bash
pimedia health
pimedia media list --type video --limit 20 --min-duration 3000
pimedia media albums --type all
pimedia media probe clip.mp4
pimedia media frames clip.mp4 --interval 1000 --out ./frames
pimedia media strip clip.mp4 --buckets 8 -o strip.jpg
pimedia media contact-sheet clip.mp4 --cols 4 --rows 3 -o sheet.jpg
pimedia media scene-cuts clip.mp4 --sheet -o cuts.jpg
pimedia media scan clip.mp4 --step 100 --max-samples 180
pimedia media analyze-audio clip.mp4
pimedia media exif photo.jpg --strip -o clean.jpg
pimedia media import content://media/external/video/media/123 -o assets/
pimedia media save out.mp4 --album Pi
```

## 4-Tier Hardware Studio Engine (`pimedia studio ...` / `pimedia render ...`)

```bash
pimedia studio check ./my-video
pimedia studio still ./my-video --at 1500 -o thumb.png
pimedia studio preview ./my-video -o preview.mp4 --verify 4
pimedia studio render ./my-video -o final.mp4 --codec hevc --verify 3 --save
pimedia studio pdf ./report.html -o report.pdf
pimedia studio cache-clear
```

## Notes
- `studio` automatically routes every job to the fastest safe hardware tier:
  - **Tier 0**: Smart GOP Passthrough (`MediaExtractor` 4-check probe + Media3 trim optimization) — 0.1–0.5s.
  - **Tier 1**: Static-HTML single-paint GPU texture + single-pass GL color grading / transitions + official Media3 `LottieOverlay`.
  - **Tier 2**: VSYNC-free API 29+ `HardwareRenderer` + `RenderNode` OES subtitles & karaoke.
  - **Tier 3**: True zero-copy `VirtualDisplay -> SurfaceTexture (OES) -> BaseGlShaderProgram` WebView compositor + multi-instance parallel segment encoding.
- Both pure HTML + `<audio>` AND mixed `<video>` + HTML flow through Media3 `Transformer` + `DefaultAudioMixer`, preserving all audio tracks cleanly.
- Use `--verify 3` (or `verifyFrames: 3`) to capture downscaled self-check JPEGs *during* render without re-decoding the output MP4.
