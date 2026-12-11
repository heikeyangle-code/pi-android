---
name: reverse-any-video
description: Analyze and recreate any reference video frame-by-frame as an editable HyperFrames or Timeline project on Pi Android using native hardware `media_library` inspection (`inspect`, `scene_cuts`, `frames`, `strip`, `scan`, `analyze_audio`) and 3-Tier Media3 + HyperFrames `studio` rendering.
---

# Reverse & Recreate Any Video (On-Device)

Rebuild a reference video into an editable HyperFrames HTML project (or Media3 Timeline JSON) using Pi Android's native hardware analyzers and 3-Tier Media3 + HyperFrames Studio renderer — **100% locally on-device** with no paid cloud auth required.

## Step 1 — Measure the Reference Accurately

1. **Exact canvas & cadence**: Run `media_library` `action: "inspect"` (or `pimedia media probe <video>`) to get exact `width`, `height`, `fps`, `durationMs`, and audio tracks. Set your root `<div data-composition-id="root" data-width="..." data-height="..." data-fps="..." data-duration="...">` to match exactly.
2. **Shot boundaries**: Run `media_library` `action: "scene_cuts"` (or `pimedia media scene-cuts <video>`) to get every cut timestamp + a visual contact sheet of all shots.
3. **Timeline overview**: Run `media_library` `action: "strip"` (`buckets: 12` or `beatAligned: true`) to see the whole pacing at a glance.
4. **Beat & audio rhythm**: Run `media_library` `action: "analyze_audio"` to extract exact BPM, beat timestamps, speech intervals, and loudness.
5. **Micro-timing inspection**: Around every entrance, exit, caption switch, or transition, pull exact consecutive frames with `media_library` `action: "frames"` (`timestampsMs: [...]`, `exact: true`), and optionally run `action: "scan"` with a `region: { x, y, w, h }` over a caption band or moving element to pinpoint exact switch frames.

## Step 2 — Rebuild Every Layer Cleanly

- **Typography, captions, cards, UI, charts, transitions, motion graphics**: Rebuild as clean deterministic HTML/CSS/SVG/GSAP (search the 456 bundled offline items first via `pimedia catalog --query "..."`).
- **Original sound**: Reference the original video/audio directly via `<audio src="<video>" data-start="0s">` (muting rebuilt video clips with `data-has-audio="false"`) so audio stays sample-accurate without double re-encoding.
- **Visual matching rules**: Read `references/match.md` for sizing text from ink bounds, crisp caption switch timing, glass/gradient/outline recipes, and motion blur.
- **People / animated footage**: See `references/people.md` and `references/animated.md` for shot-layering and animation recreation craft.

## Step 3 — Verify Against the Original & Render

1. Run `studio` `action: "check"` to verify zero lint/asset errors and check render tier (`tier0_passthrough` / `tier1_media3_hardware` / `tier2_hyperframes_oes`).
2. Spot-check critical timestamps with `studio` `action: "still"` at the same `timeMs` values you extracted from the reference video, and visually compare side by side.
3. Render the final video with `studio` `action: "render"` (`verifyFrames: [...]`, `quality: "high"`, optional `saveToGallery: true`).

## Bundled Craft References

- `references/start.md` — Project setup & handoff checklist
- `references/match.md` — Ink-level typography, caption timing, backdrop & effect matching
- `references/people.md` — Handling live-action & talking-head shots
- `references/animated.md` — Handling illustrated & animated films
