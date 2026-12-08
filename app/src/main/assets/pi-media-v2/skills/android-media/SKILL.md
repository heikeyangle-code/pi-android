---
name: android-media
description: Dual-system (PRoot Ubuntu + native Termux) reference for Pi Android native media tools, pimedia CLI, ImageDecoder image processing, and MediaStore gallery paths.
---

# Pi Android Media & `pimedia` CLI Reference

Both PRoot Ubuntu and native Termux share the same Android hardware bridge (`127.0.0.1:3175`).

## CLI Commands (usable directly in `bash` for loops & batch scripts)

```bash
pimedia health
pimedia media find --type video --limit 20
pimedia media probe clip.mp4
pimedia media frames clip.mp4 --interval 1000 --out ./frames
pimedia media image photo.heic --width 1080 --format jpg -o resized.jpg
pimedia media import content://media/external/video/media/123 -o assets/clip1.mp4
pimedia media save out.mp4 --album Pi

pimedia render check ./my-video
pimedia render still ./my-video --at 1500 -o thumb.png
pimedia render preview ./my-video -o preview.mp4 --verify 4
pimedia render video ./my-video -o final.mp4 --codec hevc --save
```

## Notes
- For batch image resizing, cropping, rotation, and HEIF/EXIF decoding, always use `media(action="image")` or `pimedia media image` (backed by Android native `ImageDecoder`) rather than installing `sharp` (which lacks prebuilt binaries on native Termux).
- Prefer `render(action="preview")` (720p, 24fps + automatic keyframes) for fast iteration before final 1080p/4K `render(action="video")`.
