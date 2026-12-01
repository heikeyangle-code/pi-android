# Bundled Pi Extensions

Extensions in this directory are copied into the guest's `$HOME/.pi/agent/extensions/` by `PiEngineHost` on startup so Pi 1.7.0 discovers them automatically.

- `pi-android-bridge/`: Registers 6 native Android tools across 4 opt-in capability groups (`media_library`, `video_compose`, `android_shizuku`, plus deferred `web_browser`, `web_render`, and `shader_render`) backed by the local loopback bridge (`127.0.0.1:3175`). Consumes 0 prompt tokens when all capability groups are off.
