---
name: openfilm
description: Author, inspect, edit, review, mix, render, and export OpenFilm Protocol 0.1 projects (`film.html` + `window.film.frame(t)` scenes) natively on Pi Android across both PRoot Ubuntu and Termux (TAWCROOT). Works alongside the native Compose Director Console and existing HyperFrames Studio.
---

# OpenFilm on Pi Android Director

Pi Android runs OpenFilm **natively inside the App** using the Jetpack Media3 1.11.1 hardware pipeline and zero-copy WebView OES overlay — no desktop Electron, Playwright, Node server, or FFmpeg is required. Both **PRoot/Proroot Ubuntu** and **Termux (TAWCROOT)** share the exact same `pimedia film` CLI and built-in `film` tool, gated by the **Hardware Studio Engine (`video_engine`)** capability switch. Prefer the `film` tool over shelling out to `pimedia film`.

## Which Tool When (Read This First)

One default front door for all video/film work: **`film`**.

| What the user wants | Use this | Not this |
| --- | --- | --- |
| 做/剪一条视频、多轨影片、加字幕、调色、混音、导出（剪映 / PR / 达芬奇 / FCPXML / SRT / VTT）、AI 审片 | **`film` tool** on a `film.html` project | `studio`, raw ffmpeg/CLI scripts |
| 只是做一个「单个 HTML 动画画面」（HyperFrames：GSAP / CSS / Lottie / WebGL / 片头 / 文字动效），或把几段现成片段按 JSON 时间线直接合成 | `studio` tool (+ HyperFrames skill) | `film` multi-track ops |
| 找素材、看素材、抽帧、量响度/节拍 | `media_library` tool | `film` / `studio` |
| 拆解/复刻一条参考视频 | `reverse-any-video` skill, then build the result with `film` | — |

Rules:
- If the user says「剪个片子 / 做个视频 / 多轨 / 加字幕 / 配乐 / 调色 / 导出」→ **`film`**（若还没有工程，先 `film(action="init")`）。
- If the user only wants one animated HTML/CSS/GSAP/WebGL shot (no multi-track timeline, no film project) → **`studio`**.
- `pimedia film ...` CLI and the `film` tool hit the exact same `/app/film/*` bridge — **prefer the `film` tool**; use `pimedia` only in terminal-oriented tasks or HyperFrames scaffold (`pimedia init/catalog/add`).
- The native Director Console (`film.html` + `.openfilm/`) is the single source of truth: the user may be watching/editing it live. Always `inspect` → `apply(baseRev)` → `look`/`diff`.

## Authoring & Collaboration Contract

1. **Single source of truth**: Every project lives in a folder with `film.html` (OpenFilm Protocol 0.1) and optional `.openfilm/{markers.json, ai.json, history/}`. Unknown attributes and unimplemented `--of-*` CSS properties (e.g. `--of-cutout`, `--of-stabilize`) are preserved verbatim so projects stay bidirectionally compatible with desktop OpenFilm.
2. **Non-destructive editing & locks**:
   - Store manual/visual tweaks (text, style, translate, scale, rotate, fade, volume keys, audio DSP) inside each clip's `overrides` attribute — never overwrite scene source code unnecessarily.
   - Always inspect first (`film` `action="inspect"`) and pass `baseRev` when calling `action="apply"`.
   - **Never mutate locked tracks (`locked`), clips with `override.lock === true`, or properties locked in `.openfilm/ai.json` (`humanLocks`).** The engine rejects locked mutations with `TRACK_LOCKED` / `CLIP_LOCKED` / `HUMAN_LOCKED`.
3. **True Multi-Layer Compositing (M0–M3)**:
   - HTML/Page `<section>` tracks are **no longer restricted to sitting above video** — they can sit **behind**, **between**, or **above** hardware `<video>` tracks in exact `film.html` z-order.
   - The compiler automatically chooses `M0` (lossless passthrough), `M1` (pure hardware + static overlays), `M2` (coalesced multi-layer sandwich compositor), or `M3` (pre-pass + composite).
4. **Deterministic pages (`window.film`)**:
   - Scene pages expose `window.film = { frame(t, how), duration?, ready?, width?, height?, frameReadsOverrides? }`.
   - Pi Android injects `window.filmHost` (`version: '0.1'`, `name: 'pi-android'`) and deterministic seeded `Math.random`.
   - Existing HyperFrames assets (461 offline components, GSAP, Lottie, anime.js, `hf-seek`) continue to work seamlessly inside scene pages.
5. **Structured visual references & collapsible Director chip**:
   - When replying about a specific moment or region, emit references like `film.html#t=1.25,3.5&xywh=0.1,0.2,0.4,0.3&clip=intro` — Pi Android turns them into clickable chips that jump straight into the collapsible Director Console (docked as a compact chip in the composer top bar when `video_engine` is enabled).

## Localized Command Map (Desktop OpenFilm -> Pi Android)

| Desktop OpenFilm | Pi Android Tool / Dual-System CLI |
| --- | --- |
| `openfilm init` | `film(action="init", projectDir, width, height)` / `pimedia film init <dir>` |
| `openfilm film inspect` | `film(action="inspect", projectDir)` / `pimedia film inspect <dir>` |
| `openfilm film look [t...]` | `film(action="look", projectDir, timesSec=[...])` / `pimedia film look <dir> --times 1.2,3.5` |
| media / loudness / speech probe | `film(action="probe", projectDir)` / `pimedia film probe <dir>` |
| what changed since a version | `film(action="diff", projectDir, entryId="<id>")` / `pimedia film diff <dir> --entry-id <id>` |
| Edit `film.html` | `film(action="apply", projectDir, baseRev, ops=[...])` / `pimedia film apply <dir> --ops '[...]'` |
| Version history / undo | `film(action="history", projectDir, subAction="list"\|"restore")` / `pimedia film history <dir>` |
| Timeline markers | `film(action="markers", projectDir, subAction="list"\|"add"\|"remove")` / `pimedia film markers <dir>` |
| `openfilm sound mix` | `film(action="mix", projectDir, targetLufs=-16, duckDb=10)` / `pimedia film mix <dir>` |
| `openfilm film render` | `film(action="render", projectDir, fps=30, quality="balanced")` / `pimedia film render <dir>` |
| Export NLE / Subtitles | `film(action="export", projectDir, format="xmeml"\|"fcpxml"\|"otio"\|"jianying"\|"srt"\|"vtt")` |

## Exact `film apply` Ops Schema

Pass `ops: [{ "op": "<name>", ... }]` with `baseRev` from `inspect`:
- `add_track`: `{ trackIndex?, id?, locked?, muted?, hidden? }`
- `set_track_flags`: `{ trackIndex, locked?, muted?, hidden? }`
- `add_clip`: `{ trackIndex, id?, kind: "video"\|"page"\|"still"\|"sound", src, atSec?, inSec?, outSec?, speed?, volume?, style? }`
- `remove_clip`: `{ clipId }`
- `move_clip`: `{ clipId, atSec, trackIndex? }`
- `trim_clip`: `{ clipId, inSec?, outSec?, atSec? }`
- `split_clip`: `{ clipId, atSec }`
- `update_clip_attrs`: `{ clipId, speed?, reverse?, volume?, muted?, disabled?, style?, soundRole? }`
- `set_override`: `{ clipId, at?, text?, s?, r?, lock?, style?: { ... } }`
- `set_stage`: `{ width, height }`
- `set_human_lock`: `{ clipId, property: "*", reason? }`
- `approve_scene`: `{ clipId, approved?, note? }`

## Seeing and checking the film (AI eyes)

- `film(action="look", projectDir, timesSec=[...])` renders the **composed** film frame(s) at those moments (video/still/HTML layers, placement, fades, color grade, captions) as PNGs plus a contact sheet — returns them as inline images. Omit `timesSec` for a whole-film 12-frame sheet.
- `film(action="probe", projectDir)` reports each clip's media facts (duration/width/height/hasAudio), loudness (LUFS/dBTP), and speech/silence ranges for timing decisions.
- `film(action="diff", projectDir, entryId="...")` shows exactly what changed vs a history snapshot (clips added/removed/modified, affected time ranges).
- After every edit batch: `look` the touched moments, then `diff` to confirm only intended clips changed.

## Honest Android Differences (vs Desktop OpenFilm References)

- `film render --loudness` is not a render flag; normalize with `film(action="mix", targetLufs=-14)` first (or `pimedia film mix --target-lufs -14`).
- Hardware-rendered clip FX: `--color-*` (ACEScct), `--of-lut` (`.cube`/`.ctf`/`.clf`), `--of-stabilize`, `--of-deflicker`, `--of-sharpen`, `--of-clarity`, `--of-grain`, `--of-vignette`, `--of-denoise` (edge-preserving spatial pass), `--of-flip`, CSS `filter` (brightness/contrast/saturate/grayscale/sepia/hue-rotate/invert), clip CSS `animation` + film `@keyframes` (translate/scale/rotate/opacity), speed-curve, audio DSP (`enhance`, `denoise`, `dereverb`, `place`, `wet`, `eq`, `channels`, `balance`, `voiceClean`, `duck`, `volume` keyframes, `pitch`/`voice` presets, `audioRepair` WAV).
- Preserved verbatim for desktop compatibility but **not yet hardware-rendered on Android**: `--of-cutout`, `--of-erase`, `--of-place` (per-layer masks), `--of-fill` (blur fill; color fill not rendered), `--of-motion-blur`, `--of-slow-motion` (flow/blend interpolation), `reverse` (plays forward with a warning), CSS `clip-path`/`mask`/`mix-blend-mode` on `<video>`/`<img>` clips.

## Bundled Upstream References (Complete & Preserved)

Read these before complex edits:
- `references/SPEC.md` — Complete OpenFilm Protocol 0.1 specification.
- `references/film-protocol.md` — Upstream `film` authoring skill.
- `references/cut-and-review.md` — Upstream `cut` timeline editing & review skill.
- `references/audio-and-color.md` — Upstream `sound` mixing & repair skill.
- `references/canvas.md` — Upstream `canvas` storyboard board skill.
