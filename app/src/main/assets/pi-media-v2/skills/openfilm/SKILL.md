---
name: openfilm
description: OpenFilm film.html projects on Pi Android. Read this before making, editing, reviewing, mixing, rendering or exporting a multi-track film, planning a storyboard, or finding/installing Community assets: use the `film` tool (init/inspect/look/probe/diff/apply/history/markers/mix/render/export/canvas/library) with the native Compose Director Console (film.html + .openfilm/{markers.json,ai.json,history/,canvas.json}). Covers clips/tracks, captions, ACEScct color/CTF/LUT, audio DSP/mix, speed-curve, locks and NLE export (Premiere/Resolve XML, FCPXML, OTIO, Jianying, SRT/VTT).
---

# OpenFilm on Pi Android Director

Pi Android runs OpenFilm **natively inside the App** using the Jetpack Media3 1.11.1 hardware pipeline and zero-copy WebView OES overlay — no desktop Electron, Playwright, Node server, or FFmpeg is required. Both **PRoot/Proroot Ubuntu** and **Termux (TAWCROOT)** share the exact same `pimedia film` CLI and built-in `film` tool, gated by the **Hardware Studio Engine (`video_engine`)** capability switch. Prefer the `film` tool over shelling out to `pimedia film`.

## Which Tool When (Read This First)

Upstream OpenFilm routes a task through one root skill to per-task skills: `film` (how `film.html` is written, played, rendered — read whole before making or changing a film), `cut` (timeline edits, keyframes the person drags), `sound` (mix, analyze, repair), `media` (bring media into `assets/`), `canvas` (storyboard board), and the Screening UI plugin (watch the film and point at what to change). On Pi Android **all of these are one tool: `film`**, with the native Compose Director Console as Cut + Screening, and the upstream skill texts preserved verbatim under `references/`.

| What the user wants (upstream skill) | On Pi Android |
| --- | --- |
| Make / change a film, write `film.html` or pages (`film`) | **`film` tool** on a `film.html` project (init if none) |
| Put project files on the timeline, trim, order, keyframes, captions, review (`cut`) | **`film` tool** ops (`add_clip` / `trim_clip` / `move_clip` / `split_clip` / `set_override` …) + Director Console |
| Mix the film's sound, measure, repair dialogue (`sound`) | **`film`** `action="mix"` / `action="probe"`; per-clip `overrides.audio` / `audioRepair` |
| Find / bring media into `assets/` (`media`) | **`media_library` tool** (device gallery) or **`film` `action="library"`** (OpenFilm Community library: packs/items/search/install/install_pack; catalog always refreshes so new upstream packs appear; installs to `assets/library/…`). AI media providers (HeyGen etc.) are not ported |
| Storyboard / canvas board (`canvas`) | **`film` `action="canvas"`** on `.openfilm/canvas.json` (list/get/apply/add/create/delete/ordered; steps: add/set/remove/wire/unwire/version, rev + base stale check) + Director Console 分镜 tab「送到时间轴」 |
| Watch the film, point at what to change (`screening`) | native **Director Console** (user side) + `film` `action="look"` / `probe` / `diff` (AI side) |

Boundary with `studio` (HyperFrames):
- **`film` is the project of record in this App**: `film.html` + `.openfilm/` + Director Console (human co-editing, locks, history, NLE export). Use it for anything the user will keep, edit, review or export.
- **`studio` is the HyperFrames HTML→video engine** ported into this App (single `index.html` composition + flat clip/audio timeline + 461 offline catalog blocks). Use it for a standalone HTML motion-graphics / kinetic-captions / chart / title / WebGL-transition render, or when the user explicitly asks for HyperFrames. A HyperFrames page can be dropped into a film as a `page` clip once it exposes `window.film.frame(t)`.
- `pimedia film ...` CLI and the `film` tool hit the same `/app/film/*` bridge — prefer the `film` tool; `pimedia` is for terminal/HyperFrames scaffold (`pimedia init/catalog/add`).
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

## Canvas (Storyboard Board)

`.openfilm/canvas.json` (other boards `.openfilm/canvases/<id>.json`), ported from `plugins/canvas/boards.mjs`:
- Read: `film(action="canvas", canvasAction="get", projectDir, board="main")` → `{canvas:{nodes,edges}, rev}` (child coords are absolute in responses).
- Write: `film(action="canvas", canvasAction="apply", projectDir, board, base=<rev>, steps=[...])`. Steps: `add` (`kind`: `note`|`file`|`group`|`cut`|`image`|`video`|`sfx`|`music`|`tts`, with `path` for file/project files, `text` for note, `inputs`, `around`, `group`, `x`,`y`,`w`,`h`), `set`, `remove`, `wire` (`from`,`to`,`order?`), `unwire`, `version` (`id`,`path`). If the board changed since `base`, returns `{stale:true, rev, canvas}` — re-read and retry.
- Add project files in a row: `canvasAction="add", files=["assets/a.mp4","assets/b.png"]`.
- Storyboard → timeline: wire each shot's file node (or its image/video node) into one `cut` node in order; the Director Console 分镜 tab can send it to `film.html` (`canvasAction="ordered"` returns the paths in cut order).
- Making nodes (`image`/`video`/`sfx`/`music`/`tts`) are stored as data; generating media needs cloud services not available offline — create files with `media_library`/local files and attach them with `version`.

## Community Library (Assets)

`film(action="library", ...)` downloads from OpenFilm's community library (`https://openfilm.dev/library/community/v2` + blobs, SHA-256 verified, cached offline in the App):
- `libraryAction="packs"` (default): refreshes the live catalog (so **newly published upstream packs/items appear automatically**), lists packs (starter packs marked); `force=true` ignores the 5-minute TTL; falls back to the cached catalog offline (`offline:true`).
- `libraryAction="items", pack="openfilm/clip-motions", query?, kind?, limit?`: lists a pack's items (from its cached shard).
- `libraryAction="search", query="whoosh", kind="sound"`: searches every pack's shard (shards cached as needed).
- `libraryAction="install", item="animation/in-fade", pack?`: downloads + verifies the item's blobs into `<project>/assets/library/<kind>-<slug>/…` and writes `saved.json`; returns project-relative `files`.
- `libraryAction="install_pack", pack="...", kind?, query?, limit?`: installs many items of a pack (limit 0 = all).
- `pimedia film library <dir> --op packs|items|search|install|install_pack [--pack ...] [--item ...] [--query ...] [--kind ...] [--limit N] [--force]`.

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
- Hardware-rendered clip FX: `--color-*` (ACEScct), `--of-lut` (`.cube`/`.ctf`/`.clf`), `--of-stabilize`, `--of-deflicker`, `--of-sharpen`, `--of-clarity`, `--of-grain`, `--of-vignette`, `--of-denoise` (edge-preserving spatial pass), `--of-flip`, `--of-fill` (blur [0..100] or a CSS color filling the stage behind the clip), CSS `filter` (brightness/contrast/saturate/grayscale/sepia/hue-rotate/invert), clip CSS `animation` + film `@keyframes` (translate/scale/rotate/opacity), speed-curve, audio DSP (`enhance`, `denoise`, `dereverb`, `place`, `wet`, `eq`, `channels`, `balance`, `voiceClean`, `duck`, `volume` keyframes, `pitch`/`voice` presets, `audioRepair` WAV).
- Preserved verbatim for desktop compatibility but **not yet hardware-rendered on Android**: `--of-cutout`, `--of-erase`, `--of-place` (per-layer masks), `--of-motion-blur`, `--of-slow-motion` (flow/blend interpolation), `reverse` (plays forward with a warning), CSS `clip-path`/`mask`/`mix-blend-mode` on `<video>`/`<img>` clips.

## Bundled Upstream References (Complete & Preserved)

Read these before complex edits:
- `references/SPEC.md` — Complete OpenFilm Protocol 0.1 specification.
- `references/film-protocol.md` — Upstream `film` authoring skill.
- `references/cut-and-review.md` — Upstream `cut` timeline editing & review skill.
- `references/audio-and-color.md` — Upstream `sound` mixing & repair skill.
- `references/canvas.md` — Upstream `canvas` storyboard board skill.
