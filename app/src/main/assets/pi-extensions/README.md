# Built-in Android Extension (`builtin:pi-android-bridge`)

Pre-compiled into `app/src/main/assets/guest/sdk-host/host.bundle.mjs` via `tools/sdk-host/build-bundle.mjs`.

| File | Purpose |
| :--- | :--- |
| `pi-android-bridge/index.ts` | Registers 4 native Android media & GPU tools (`media_library`, `video_compose`, `web_render`, `shader_render`) under namespace `android_media` with 0-token idle overhead and `deferred` exposure for secondary GPU renderers |
| `pi-android-bridge/client.ts` | Reads `device-bridge.json` (0-HTTP cold-start `usableCapabilities` snapshot), sends authenticated loopback HTTP calls to `127.0.0.1:3175`, and polls async render jobs with `AbortSignal` cancellation |
