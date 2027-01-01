# Background Music (BGM) — Pi Android

Pi Android does **not** bundle desktop HeyGen music retrieval, Lyria, or MusicGen CLI scripts. One music bed per composition comes from local audio files in the workspace or Android Gallery, mixed natively by Media3 and `hf-audio-fx.js`.

## Finding & Importing Local Music

- Search device audio: `pimedia media find --type audio` (or `media_library` `list` with `kind: "audio"`).
- Copy or import the chosen track into `assets/bgm/` (`pimedia media import <uri> --out assets/bgm/track.mp3`).
- Inspect BPM, beat timestamps, loudness, and duration before cutting:
  ```bash
  pimedia beats assets/bgm/track.mp3 --json
  pimedia audio assets/bgm/track.mp3 --json
  ```

## Placing & Mixing BGM in HyperFrames HTML

```html
<audio
  id="bgm"
  src="assets/bgm/track.mp3"
  data-start="0s"
  data-in="12s"
  data-volume="0.20"
  data-fade-in="0.4s"
  data-fade-out="1.5s"
  data-auto-duck="true"
></audio>
```

- **Volume targets**: `0.15–0.30` as a bed under narration/dialogue; `0.60–0.85` for a silent/music-driven cut with no voice.
- **Ducking under speech**: set `data-auto-duck="true"` (or pass explicit `data-duck-windows='[[startMs, endMs], ...]'` from `pimedia audio` / `pimedia media analyze-audio` `speechRanges`, optional `data-duck-db="-14"`).
- **Beat-synced cuts**: align major scene transitions and motion hits to the beat timestamps from `pimedia beats`.

## Edit-Point & Pacing Craft

- **Skip quiet intros on short videos**: do not assume `0s` of a track is the best edit point. Check the opening against later 5-second sections; if the intro is a slow build, trim with `data-in` to start on a stronger, clean musical entrance.
- **Smooth edges**: use a short fade-in (`0.3–0.5s`) and a longer fade-out (`1.2–2.0s`) so the track never cuts off abruptly.
- **Cover the full cut**: repeat the duration check whenever composition length changes so the music covers the entire video without leaving a silent tail.
