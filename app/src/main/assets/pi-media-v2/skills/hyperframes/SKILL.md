---
name: hyperframes
description: Read first to make, edit, animate or render any video with HyperFrames (HTML rendered to video), including launch films, explainers, music videos, charts, maps, vertical clips, title cards, captions and overlays. Holds the render contract, the work loop and what each kind of video needs.
---

# HyperFrames

HyperFrames renders HTML to video by seeking a paused timeline frame by frame, so every render is identical. Use it unless another framework or a plain recording is asked for. On Pi Android, run the local CLI as `pimedia <command>` (100% offline hardware WebCodecs + Media3 pipeline; run `pimedia --help` for commands).

`index.html` is the root composition: it declares the video's variables and mounts one scene per sub-composition from `compositions/`. Media and fonts live in `assets/`. A new project: `pimedia init <dir>` (bare slug scaffolds `videos/<slug>/`). A website as the subject: use local screenshots/assets (via workspace or `pimedia media`).

Build what was asked: no voiceover or captions and no new aspect ratio unless the request or the source calls for them; a film over ~15 s that tells something gets music and sound on its visible actions unless the person asked for silence (`references/sound.md`). A new video is 1920×1080 at 30 fps. A question, a hold or a loose idea gets an answer or a proposal, not an edit. Before hand-writing a named effect, transition, caption style, chart or card, search the registry (`/hyperframes-registry`). Any media (footage, voice, music, SFX, grading, audio FX): `/media-audio-sfx`. Show real things from their source (the product's screens, the brand's logo, a real place's imagery); draw only what has none.

## Contract

`pimedia check <project>` (and `pimedia lint <project>` offline) reports most violations with a `Fix:` line.

1. Every timed element has `class="clip"`, `data-start` and `data-duration` in seconds, and shows over `[start, start + duration)`: land an end state just before its end. `data-track-index` is only a lane (clips that never overlap share one: `references/format.md`); paint order is `z-index`.
2. The video's length is the root's `data-duration`: overrun is cut, an early end holds the last frame.
3. Each composition builds one paused timeline and registers it after its tweens: `window.__timelines["<data-composition-id>"] = tl`.
4. No `Date.now()`, unseeded `Math.random()`, network fetches, timers or `repeat: -1`. Everything visible is a function of timeline time.
5. Never tween `display`, `visibility` or `autoAlpha` on a `.clip`; animate a child. Nested layers hide by `autoAlpha`, not `visibility`.
6. No CSS `transform` on an element GSAP transforms; animate transforms, not `left`/`top`/`width`/`height`.
7. Never `play()`, `pause()` or seek media. A `<video>` keeps its sound with `data-has-audio="true"`, else it is `muted`; music, voice, replacement sound and J/L cuts are a separate `<audio>`.
8. Every `<audio>` has an `id` or it is left out of the mix. No `crossorigin` on media. Time the `<video>`, never its wrapper.
9. Only the bundled/system fonts (`references/format.md`) resolve by name; any other family needs `@font-face` to a file in `assets/fonts/`.
10. Asset paths: `assets/...` (no leading `/`), in sub-compositions too.
11. Grades, grain, blur and vignettes on footage go through HTML `data-color-grading` / `data-vfx-chain` attributes (`/media-audio-sfx`, rendered by bundled `hf-color-grading.js` / `hf-vfx.js`), never CSS filters. A blur that only lasts through a transition may be a CSS filter on the wrapper (HDR renders drop it).
12. A scene file puts its styles, markup and scripts inside `<template>` and styles its root as `#root`. Intended overflow or overlap: `data-layout-allow-overflow`, `data-layout-allow-overlap`.

## Keep it editable

Keep the tags you write clean and structured for iterative edits.

- One scene per sub-composition, short readable ids; the root holds only scene hosts, media and audio.
- Timed elements are written in the HTML, not made by script, each with a stable `id`.
- Copy, brand colours and swappable media are variables: declare each in `data-composition-variables`, then bind it (`data-var-text`, `data-var-src`, `var(--id)`).
- One kind per track: `data-track-kind="graphics"` on scene and overlay hosts, `captions` on the one host that holds every caption group.
- Content stays inside the 90% action-safe box, captions and key text inside 80% title-safe; never draw guide overlays into the frame.

## Work loop

- First, `pimedia memory --json`: the person's standing preferences, kept unless this request differs. When they state one ("always", "never", "from now on"), run `pimedia memory add "<their words>"` and say so.
- Before design work on a new or resumed project: `pimedia doctor --json`. Verify bundled lint/registry/runtime assets and local bridge availability now, not at render time.
- An existing project: `pimedia timeline <project>` shows what plays when; before any change, `pimedia history <project> --since mine` (or `pimedia catch-up <project>`) shows what the person changed since your last turn: build on it.
- A new film over ~15 s that tells something: its type's file (below), then `references/story.md`: three storylines that are three different films, in words only; the person picks unless they asked for the file or no stops. Then `SPEC.md` (`references/spec.md`): every adjective as a number, the defaults banned by name, the shots by frame.
- After your last edit: `pimedia check <project>` (or `pimedia lint <project>`); fix every error, weigh every warning. A film: `pimedia snapshot <project> --review` and `references/review.md`, ending in `REVIEW.md`. A small edit: snapshot what you changed (`--at`, `--range`) and look before you reply.
- Render when the person approves the preview, asks for the file or asks for no stops, after your check and review pass; otherwise share the fast preview (`pimedia preview <project>`) or review stills and wait.

## Preview & Delivery on Pi Android

- For fast visual review before final export, render a 720p hardware preview with `pimedia preview <project>` (or keyframe stills with `pimedia snapshot <project> --review`).
- For final delivery, render with `pimedia render <project> -o <out.mp4>` (pass `--save` or `pimedia media save <out.mp4>` if the user asks to save to Android Gallery).
- When `pimedia history` or `pimedia catch-up` reports edits by the user since your last turn, build on their edits rather than overwriting them.

## What to read

| The request | Read |
| --- | --- |
| A video to copy or remake | `/reverse-any-video` |
| Another film's style on a new topic | `references/look.md` |
| Launch, promo, feature | `references/types/launch.md` |
| Explainer, tutorial | `references/types/explainer.md` |
| Music video | `references/types/music.md` |
| Chart, numbers | `references/types/data.md` |
| Vertical or social clip | `references/types/vertical.md` |
| 3D, simulation, generative | `references/types/3d.md` |
| Character, mascot, story short | `references/types/character.md` |
| A real place or map; a website, PR or script; kinetic type | `references/film.md` |
| Captions; cards over a talking head | `references/captions.md`; `references/overlays.md` |
| Motion: eases, titles, cuts, punch-ins, speed, holds | `references/motion.md` |
| Scenes, attributes, retiming, media, lint; GSAP, Lottie, 3D, canvas | `references/format.md`; `references/runtimes.md` |

Decks: `/slideshow`. Remotion source: `/remotion-to-hyperframes`. Android device media & Gallery: `/android-media`.
