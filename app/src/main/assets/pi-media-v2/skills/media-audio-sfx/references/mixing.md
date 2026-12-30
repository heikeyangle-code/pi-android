# Mixing on Pi Android (Media3 Hardware Audio Pipeline)

On Pi Android, all `<audio>` and `<video>` audio streams are decoded, mixed, automated, and ducked natively by **Jetpack Media3** (`GainProcessor`, `SpeedProvider`, `SonicAudioProcessor`, `SilenceSkippingAudioProcessor`, `ChannelMixingAudioProcessor`, `ChannelMappingAudioProcessor`) — shared by both Tier 1 Timeline JSON and Tier 2 HyperFrames HTML.

## Level and fades

| Attribute                       | Meaning                                                                                                     |
| ------------------------------- | ----------------------------------------------------------------------------------------------------------- |
| `data-volume`                   | Track gain, 1 = 0 dB (valid range `0..3.98`, where `3.98 = +12 dB`)                                         |
| `data-fade-in`, `data-fade-out` | Edge fades (e.g. `400ms`, `0.5s`)                                                                           |
| `data-playback-rate`            | Constant speed on `<video>` and `<audio>`, 0.25–8, pitch preserved (keep speech within 0.85–1.15)           |

A crossfade is two clips on different tracks that overlap, each with a fade.

## `data-automation`: native Media3 envelopes & Web Audio FX

```html
<audio
  id="music"
  data-automation='{"version":1,"lanes":[{"target":"volume","points":[{"t":0,"v":1},{"t":2.5,"v":0.35},{"t":6,"v":1}]}]}'
  …
></audio>
```

- Supported targets on Pi Android:
  - `volume`: runs directly on official Media3 `GainProcessor` (`GainProvider`), valid range `0..1.0` (multiplies `data-volume`; keep any boost `> 1.0` in `data-volume` up to `3.98`). Works on `<audio>`, `<video>`, and Timeline JSON `automation` / `volumeAutomation`.
  - `rate`: ratio-eased speed ramp on `<video>` and `<audio>` (`0.25..8`, overrides `data-playback-rate`), compiled directly into official Media3 `SpeedProvider`.
  - `fx.*` + `data-fx-chain` + `<hf-audio-group>`: official HyperFrames Web Audio DSP chains (EQ, compressor, reverb, delay, filters, gain, group buses, and root master bus `data-fx-chain`) are natively pre-baked offline via Chromium `OfflineAudioContext` + bundled `hf-audio-fx.js`, then fed into Media3's hardware mixer with zero overhead when unused. You can also combine them with native Media3 `audioEffects` (`gain_curve`, `pitch`, `skip_silence`, `channel_mix`, `channel_map`) in Timeline JSON.
- `t` is seconds from the start of the clip (or `timeMs` in milliseconds).
- A lane holds its first value back to the clip's start and its last value to its end, so a bed that starts before the voice needs an explicit full-level point at `t: 0`.
- `curve` (`-1..1`) bends the segment leaving a point. 512 points per lane at most.

## Music under a voice (Auto-Ducking)

On Pi Android, auto-ducking runs directly on Media3's official `GainProcessor` (`GainProvider`) with smooth 40 ms pre-attack / 120 ms release ramps and accurate timing across looped (`loop`) BGM tracks:
- **Automatic ducking**: add `data-auto-duck="true"` (and optional `data-duck-db="-14"`) on the `<audio>` BGM track (or `"autoDuck": true` in Timeline JSON `audioTracks`) alongside a voiceover `<audio>` or talking `<video>`. When `duckWindows` is omitted, the render pipeline automatically analyzes the foreground audio tracks via `MediaAnalyzerEngine.analyzeAudio` (`speechRanges` / `activeRanges`) and populates the ducking windows before mixing.
- **Explicit speech windows**: pass `data-duck-windows='[[1000,4000],[6000,8500]]'` on `<audio>` (or `duckWindows: [[startMs, endMs], ...]` in Timeline JSON) using `speechRanges` from `media_library` `analyze_audio`, or author a `volume` automation lane dropping BGM to ~0.25–0.35 during speech.
- **Verify the mix**: run `pimedia media analyze-audio <rendered.mp4>` after rendering to confirm True-Peak stays below −1 dBTP and loudness sits around −16 to −14 LUFS.

## Group roles

Organize audio tracks cleanly by role (`voiceover`, `music`, `sfx`) on separate `data-track-index` lanes so levels and fades stay easy to audit and balance.
