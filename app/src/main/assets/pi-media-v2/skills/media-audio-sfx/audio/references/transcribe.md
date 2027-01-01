# Transcription & Speech Timing (Pi Android)

Pi Android does **not** bundle ASR models inside `pimedia`. Choose the lightest workflow that fits:

1. **Existing subtitles / script**: use any user-supplied `.srt` / `.vtt` / JSON transcript directly.
2. **Known script + speech timing**: run `media_library(action="analyze_audio", source=...)` or `pimedia media analyze-audio <file>` to extract `speechRanges` and align the script across spoken intervals.
3. **Offline on-device ASR (on-demand, only when automatic transcription is needed)**: download `sherpa-onnx` (v1.13.8 `-shared`) + `silero_vad.onnx` + `SenseVoice-Small` once into `~/.cache/pi-asr/` and reuse forever.

## On-Demand Offline ASR (`sherpa-onnx` + Silero VAD + SenseVoice-Small)

**Avoid**: Do **not** `npm install @huggingface/transformers` (fails/OOMs on Android) and do **not** `pip install sherpa-onnx` on Termux (glibc wheel incompatible / triggers C++ build). Do **not** download the 156 MB `-static` tarball when the 16–28 MB `-shared` tarball works.

- **Cache root**: `~/.cache/pi-asr/` (check if `bin/sherpa-onnx-vad-with-offline-asr`, `silero_vad.onnx`, `sense-voice/model.int8.onnx`, and `sense-voice/tokens.txt` already exist before downloading).
- **Binary package** (detect via `uname -o`: `Android` = Termux bionic, `GNU/Linux` = Ubuntu PRoot glibc):
  - Termux: `sherpa-onnx-v1.13.8-android-aarch64-termux-shared.tar.bz2` (~16 MB)
  - Ubuntu PRoot: `sherpa-onnx-v1.13.8-linux-aarch64-shared-cpu.tar.bz2` (~28 MB)
  - Download fallback order (works with or without VPN):
    1. `https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/<pkg>`
    2. `https://gh-proxy.org/https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/<pkg>`
    3. `https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/<pkg>`
    *(Ubuntu PRoot alternative if GitHub proxies fail: `pip install sherpa-onnx -i https://mirrors.aliyun.com/pypi/simple/`)*
- **`silero_vad.onnx`** (~644 KB), fallback order:
  1. `https://modelscope.cn/models/pengzhendong/silero-vad/resolve/master/silero_vad.onnx`
  2. `https://gh-proxy.org/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx`
  3. `https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx`
- **SenseVoice-Small** (`model.int8.onnx` ~228 MB + `tokens.txt` ~315 KB), fallback order:
  1. `https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/<file>`
  2. `https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/<file>`

### Invocation & Output Format
```bash
ASR_DIR="$HOME/.cache/pi-asr"
ffmpeg -y -i input.mp4 -ar 16000 -ac 1 -c:a pcm_s16le /tmp/asr.wav
LD_LIBRARY_PATH="$ASR_DIR/lib" "$ASR_DIR/bin/sherpa-onnx-vad-with-offline-asr" \
  --silero-vad-model="$ASR_DIR/silero_vad.onnx" \
  --sense-voice-model="$ASR_DIR/sense-voice/model.int8.onnx" \
  --tokens="$ASR_DIR/sense-voice/tokens.txt" \
  --sense-voice-use-itn=true \
  --num-threads=4 \
  /tmp/asr.wav
```
- **WAV format**: `sherpa-onnx-vad-with-offline-asr` only reads RIFF PCM WAV (`-c:a pcm_s16le`, not MP4/MP3); stereo WAV drops the right channel, so `-ar 16000 -ac 1` properly downmixes stereo and avoids internal resampling.
- **Punctuation / ITN**: `--sense-voice-use-itn` defaults to `false`; pass `--sense-voice-use-itn=true` (or `=1`) for Chinese/multilingual punctuation and normalized numbers.
- **Output**: `stdout` emits `<start_sec> -- <end_sec>: <text>` per VAD segment (`stderr` carries logs). Normalize into `[{ "id": "w0", "text": "...", "start": 0.512, "end": 3.240 }]` and clean silence/non-word artifacts per `captions/transcript-handling.md`.
