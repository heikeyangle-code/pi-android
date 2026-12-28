# Requirements & Caches (Pi Android)

Pi Android runs media authoring, audio analysis, SFX, and hardware rendering **100% locally on-device** with zero desktop accounts, zero cloud login, and zero Homebrew/Python prerequisites:

- **Bundled offline (always available)**:
  - `media_library` / `studio` native Android tools + `pimedia` CLI (in both Termux and Ubuntu PRoot)
  - 19 offline SFX tracks (`pimedia sfx list`)
  - 461+ offline HyperFrames registry blocks/components (`pimedia catalog` / `pimedia add`), CSS themes, frame presets, and WebGL transitions
  - Hardware `analyze_audio` (LUFS, True-Peak, speech-over-music VAD `speechRanges`, BPM/beats)
- **Optional on-demand offline ASR cache** (`~/.cache/pi-asr/`, ~250 MB total):
  - Downloaded **only** when automatic speech-to-text transcription is needed (`sherpa-onnx` v1.13.8 `-shared` + `silero_vad.onnx` + `SenseVoice-Small`). See `transcribe.md` for verified mirrors and invocation.
- **Optional external APIs**:
  - Not required. Only used if the user explicitly supplies an external TTS/ASR API key.
