---
name: remotion-to-hyperframes
description: Migrate a Remotion video project (TSX/JSX, Sequence, Series, useCurrentFrame, interpolate, spring, TransitionSeries, @remotion/lottie) into an editable HyperFrames project, checked against the original frame by frame. Use when importing, converting, porting or migrating Remotion code.
---

# Remotion to HyperFrames

Turn a Remotion project into a HyperFrames project that renders to the same video and stays editable. Build to the `/hyperframes` contract; `pimedia check <project>` catches violations.

## Pick a level per component

| Remotion source | Level | Result |
| --- | --- | --- |
| `<AbsoluteFill>`, `<Sequence>`, `<Series>`, `<Loop>`, `<Freeze>`, `<TransitionSeries>`, `interpolate()`, `spring()`, `<Img>`, `<Video>`, `<Audio>`, `<Lottie>`, CSS/SVG | **Native** | Plain HTML, CSS and GSAP in a sub-composition under `compositions/` |
| Three.js, Canvas 2D, D3, Mapbox, custom shaders, physics, imperative libs | **Hosted** | Keep the library code; HyperFrames drives its clock |
| Server-side or network data fetched at render time, or a native binary | **Ask** | Stop and ask before dropping or freezing it |

Prefer Native wherever it fits: a Native scene is fully editable as plain HTML/CSS/GSAP. Mix levels freely across scenes in one project.

## Native

1. Read the entry (`Root.tsx` or `index.ts`) and every `<Composition>`'s `width`, `height`, `fps`, `durationInFrames` and `defaultProps`. Write them to the root composition. Read `calculateMetadata` if present.
2. Convert frame numbers to seconds (`frame / fps`) and translate every visual element and animation using the tables below. Add `*, *::before, *::after { box-sizing: border-box; }` once in the root `index.html` `<style>`: without it every bordered or padded element grows by its border and padding.
3. Keep it editable: the source's props become `data-composition-variables` bound with `data-var-text`, `data-var-src` or `var(--id)`; each `Sequence` becomes a timed clip or a sub-composition; a reused component becomes one sub-composition mounted several times with `data-variable-values`.
4. Compare frame by frame: extract reference frames with `pimedia measure frames <original.mp4> --times ...` and compare side-by-side against `pimedia snapshot <project> --at <t,…>` at those times without rendering; sample every scene and both sides of every cut. Then render with `pimedia render <project> -o hf.mp4` and visually verify key cuts and worst moments (`references/eval.md`).
5. Write what didn't translate cleanly (dropped volume ramps, approximated presentations, substituted fonts) to `TRANSLATION_NOTES.md`.

| Remotion | Read |
| --- | --- |
| `Composition`, `defaultProps`, `schema`, `calculateMetadata` | `references/parameters.md` |
| `Sequence`, `Series`, `Loop`, `AbsoluteFill`, `Freeze` | `references/sequencing.md` |
| `useCurrentFrame`, `interpolate`, `spring`, `Easing`, `interpolateColors` | `references/timing.md` |
| `Audio`, `Video`, `Img`, `IFrame`, `staticFile`, `delayRender` | `references/media.md` |
| `TransitionSeries`, `@remotion/transitions` | `references/transitions.md` |
| `@remotion/lottie` | `references/lottie.md` |
| `@remotion/google-fonts`, `Font.loadFont`, `@font-face` | `references/fonts.md` |
| What can't be ported | `references/limitations.md` |

Before hand-building a named visual the source used, search `pimedia catalog --query "<the visual, in English>" --json`: it ranks the whole registry offline with nothing installed.

## Hosted

Keep the code and let HyperFrames own the clock: it draws the frame for the time it is given. The seek protocol and the built-in adapters for Lottie, Three.js, anime.js, WAAPI and CSS animations are in `../hyperframes/references/runtimes.md`. No `requestAnimationFrame` loop or timer as the time source, seeded randomness only, and `data-duration` on the root when nothing else defines the length.

## Media

`<video class="clip" data-has-audio="true" src="assets/x.mp4" ...>`, or `muted` when it is silent. Nothing else is needed.

In the final message, list each imported part with its level, what can be edited cleanly via variables/scenes, and how the frame-by-frame comparison came out.
