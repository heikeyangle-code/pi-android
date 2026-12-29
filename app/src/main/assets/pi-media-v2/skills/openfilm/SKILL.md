---
name: openfilm
description: Author, inspect, edit, review, mix, render, and export OpenFilm Protocol 0.1 projects (`film.html` + `window.film.frame(t)` scenes) natively on Pi Android across both PRoot Ubuntu and Termux (TAWCROOT). Works alongside the native Compose Director Console and existing HyperFrames Studio.
---

# OpenFilm on Pi Android Director

Pi Android runs OpenFilm **natively inside the App** using the Jetpack Media3 1.11.1 hardware pipeline and zero-copy WebView OES overlay — no desktop Electron, Playwright, Node server, or FFmpeg is required. Both **PRoot/Proroot Ubuntu** and **Termux (TAWCROOT)** share the exact same `pimedia film` CLI and built-in `film` tool, gated by the **Hardware Studio Engine (`video_engine`)** capability switch.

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
| Edit `film.html` | `film(action="apply", projectDir, baseRev, ops=[...])` / `pimedia film apply <dir> --ops '[...]'` |
| Version history / undo | `film(action="history", projectDir, subAction="list"\|"restore")` / `pimedia film history <dir>` |
| Timeline markers | `film(action="markers", projectDir, subAction="list"\|"add"\|"remove")` / `pimedia film markers <dir>` |
| `openfilm sound mix` | `film(action="mix", projectDir, targetLufs=-16, duckDb=10)` / `pimedia film mix <dir>` |
| `openfilm film render` | `film(action="render", projectDir, fps=30, quality="balanced")` / `pimedia film render <dir>` |
| Export NLE / Subtitles | `film(action="export", projectDir, format="jianying"\|"fcpxml"\|"otio"\|"srt"\|"vtt")` |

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

## Honest Android Differences (vs Desktop OpenFilm References)

- `pimedia film look` and `film render --loudness` are **not implemented** on Android; use `media_library` / `pimedia still` for frame inspection and `pimedia film mix --target-lufs -14` for loudness normalization.
- Hardware-rendered clip FX: `--color-*` (ACEScct), `--of-lut` (`.cube`/`.ctf`/`.clf`), `--of-stabilize`, `--of-deflicker`, and audio DSP (`enhance`, `denoise`, `dereverb`, `place`, `wet`, `eq`, `channels`, `balance`, `voiceClean`, `duck`, `volume` keyframes).
- Preserved verbatim for desktop compatibility but **not yet hardware-rendered on Android**: `--of-cutout`, `--of-denoise`, `--of-erase`, `--of-sharpen`, `--of-vignette`, `--of-grain`.

## Bundled Upstream References (Complete & Preserved)

Read these before complex edits:
- `references/SPEC.md` — Complete OpenFilm Protocol 0.1 specification.
- `references/film-protocol.md` — Upstream `film` authoring skill.
- `references/cut-and-review.md` — Upstream `cut` timeline editing & review skill.
- `references/audio-and-color.md` — Upstream `sound` mixing & repair skill.
