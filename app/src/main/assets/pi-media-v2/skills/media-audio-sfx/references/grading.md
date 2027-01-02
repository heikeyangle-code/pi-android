# Color grading — grade blocks and LUTs

Use `data-color-grading` (rendered locally by bundled `hf-color-grading.js`) when you need a canonical HyperFrames grading/effects payload for an `<img>` or `<video>`. Core presets, shader effects, wheels/curves/HSL secondary controls, and local `.cube` 3D LUTs all run 100% offline on Pi Android.

For a vague but explicit polish request, do not jump directly from intent to a
preset name. Read `media-treatments.md`, choose a treatment whose subject and
avoid rules match the actual media, apply its conservative base with only
justified bounded tuning, then complete its visual verification steps. A named
owned treatment uses the exact preset/payload in its recipe; do not assemble an
unrelated LUT first.

Stop here and use that treatment workflow for requests such as retro, old home
video, camcorder, film, print, ASCII, glitch, privacy, or a media reveal. Do not
assemble those from a generic LUT plus handmade CSS vignette/grain/opacity.

**Never `cat`/read a `.cube` file into context.** A 3D LUT is ~size^3 lines of raw numbers (33^3 ≈ 36k lines at the default size). It bloats context and carries zero human/agent-legible signal. To understand or choose a LUT, use `pimedia snapshot --at ...` before/after visual inspection to see it rendered. Read `<project>/.media/index.md` or `luts/index.json` for descriptions; never read the LUT body itself.

Preset-first payloads use the core runtime vocabulary and need no external `.cube` file:

```json
{
  "preset": "warm-daylight",
  "intensity": 1
}
```

Author the payload directly on the target real media element in HTML:

```html
<video
  id="hero"
  class="clip"
  src="assets/scene.mp4"
  data-color-grading='{"preset":"warm-daylight","intensity":1}'
></video>
```

For visual shader VFX layers (such as `fractalNoise`, `displacementMap`, `lumaMatte`, `noise`, or `waveWarp`), author the JSON array on `data-vfx-chain` (rendered locally by bundled `hf-vfx.js`). To clear a treatment, remove `data-color-grading` (and any animated `--hf-color-grading-*` inline styles) or `data-vfx-chain` from the element.

Do not invent unknown keys or generate/hand-edit a `.cube` LUT merely to combine controls already owned by the realtime `hf-color-grading.js` shader (exposure, contrast, saturation, vibrance, temperature, tint, lift/gamma/gain wheels, RGB/hue curves, secondary HSL, vignette, grain, blur, bloom, kuwahara, pixelate, ascii, dither).

For seek-safe effect motion, animate only the runtime-supported CSS properties
on that same real media element with its registered paused GSAP timeline:

| CSS property                       | Range   |
| ---------------------------------- | ------- |
| `--hf-color-grading-intensity`     | 0 to 1  |
| `--hf-color-grading-lut-intensity` | 0 to 1  |
| `--hf-color-grading-exposure`      | -2 to 2 |
| `--hf-color-grading-blur`          | 0 to 1  |
| `--hf-color-grading-bloom`         | 0 to 3  |
| `--hf-color-grading-kuwahara`      | 0 to 1  |
| `--hf-color-grading-pixelate`      | 0 to 1  |
| `--hf-color-grading-ascii`         | 0 to 1  |
| `--hf-color-grading-dither`        | 0 to 1  |

Once set (inline, in a stylesheet or on a parent), a property overrides the
payload's value for that control, so set it only on media you animate: put the
tween's first value in the element's inline `style`, then use finite `tl.to()`
keyframes. Leave it unset for a static grade. Do not use a frame-zero `tl.set()`, CSS
animation clocks, timers, random values, or `onUpdate` callbacks. The static
`data-color-grading` payload remains the fallback and source of the other
controls.

For a reusable color transform beyond the preset vocabulary, place a validated
`.cube` file under `assets/luts/` (or `.media/luts/`) and reference it from `data-color-grading`:

```json
{
  "intensity": 1,
  "lut": { "src": "assets/luts/grade_001.cube", "intensity": 0.85 }
}
```

Parametric math cannot reproduce real film stocks or scanned emulsion
transforms — use a real scanned `.cube` file for those. Verify any grade or LUT visually by comparing before/after frames with `pimedia snapshot <project> --frames 3 --no-end --out snapshots/grade-after`.

To inspect source color metadata, bit depth, transfer function (SDR vs HDR HLG/PQ), and exposure/brightness signal on Pi Android before grading, run:

```bash
pimedia media probe assets/scene.mp4
pimedia media scan assets/scene.mp4 --step 250
```

Treat signal metadata and brightness scans as diagnostic starting points for visual review, not automatic neutralization of intentional color. Do not silently grade HDR/HLG/PQ or camera LOG footage through the Rec.709/SDR realtime shader without flagging it.
