---
name: reverse-any-video
description: Rebuild any video file as an editable HyperFrames project - motion graphics, talking heads, live action or AI-generated footage - checked against the original frame by frame. Use to reverse, recreate, remake, replicate or copy a video, or 「复刻这个视频」「照着这个视频做一个」.
---

# Reverse a video

The result is a HyperFrames project whose render matches the original frame for frame and stays editable. Build to the `/hyperframes` contract and work with `pimedia` local media tools and your own eyes. Reverse videos the person has the right to use.

Open by probing the video (`pimedia media probe <video>`) and scaffolding the project (`pimedia init <project> --width <w> --height <h> --fps <fps> --duration <dur>s`) following `references/start.md`. Resuming (a `REVERSE.md` or half-built project) opens the same. Rebuild the video as it is; remix it only when the person asks.

## The original decides the frame

1. From `pimedia media probe <video>`: the root composition is that size exactly, `data-fps` is its rate (NTSC stays a fraction: `30000/1001`) and its duration is the video's frames ÷ fps, not the audio's length. `init`'s default canvas is wrong for most videos.
2. `pimedia measure cuts <video>`: every cut with its frame, including jump cuts and punch-ins inside one take. Every shot starts at its listed time. Write times as frame ÷ fps rounded down (frame 83 at 30 fps is `2.766666`): `2.767` lands a frame late.
3. The sound is the original's: play it as one `<audio src="assets/<video>">` over the whole film (no extracted or re-encoded track); every `<video>` clip is `muted`.
4. Read consecutive frames wherever something changes: each cut, entrance, exit and transition, a few frames either side (`pimedia measure frames <video> --range a,b --every 0.05s --exact`). Sheets a second or a quarter apart miss 1–3-frame timing, which way things enter and leave, blurs and dissolves at cuts, and one-frame flashes.

## Every layer

- **A component** (text, captions, stickers, cards, UI and screen recordings, charts, maps) is rebuilt in HTML.
- **A sub-asset** placed inside the frame (a photo, a clip, an album cover, a logo or app icon, the people in a photo or collage) is extracted from the original or supplied as a real asset in `assets/`; never redraw real logos by hand.
- **A person on screen** (live-action / talking-head shots): `references/people.md`.
- **An animated or painted film:** `references/animated.md`.
- Never play the original's whole frame unchanged when rebuilding graphics layers.

What decides whether drawn things match, in `references/match.md`: text sized from its ink, caption switch frames from the caption band's pixels, hard switches, the backdrop, motion blur, and recipes for glass, gradient, sweeping fills and outlines. Look at every large word through its whole life before you build it.

## Check once, at the end

1. While building, check a few moments without rendering a full video: `pimedia snapshot <project> --at t,t,…` compared directly against `pimedia measure frames <video> --times ... --exact`.
2. When every shot has content: `pimedia check <project>` and fix its errors. Keep what the original itself does (its colours, its tiny text) even when `check` flags it. Then render locally with `pimedia render <project> -o <out.mp4> --quality high` and visually compare key cuts, transitions, duration, and audio alignment against the original.
3. Fix what you see that is off: a missing cut or element, a wrong time, size, weight or colour. Render and verify once more, then stop.

Work alone: one agent holding the whole film beats subagents that each re-watch it. Write a short `REVERSE.md` at the end: what is rebuilt vs kept as trimmed footage, what is approximate (a substituted font), and what you verified frame by frame. Hand over per `references/start.md`.
