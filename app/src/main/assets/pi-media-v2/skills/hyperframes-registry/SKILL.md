---
name: hyperframes-registry
description: 456 ready-made HyperFrames blocks, components, and examples bundled 100% offline as editable HTML/CSS/JS source — transitions, overlays, titles, kinetic type, captions, charts, 3D, camera moves, UI motion. Search with `pimedia catalog` and install offline with `pimedia add`.
---

# HyperFrames Registry (456 Bundled Offline Items)

All **456 official HyperFrames items** (238 components, 210 blocks, 8 complete examples) plus the full searchable catalog index (`title`, `description`, `tags`) are **bundled locally inside Pi Android** (`registry-bundle.json.br` + `catalog-index.json`). Searching and installing work **100% offline in ~25 ms** with zero network requests and zero telemetry.

## Find & Install Offline

```bash
# Search by English keywords, type, or tag (ranks name, title, tags, description):
pimedia catalog --query "kinetic headline wipe" --json
pimedia catalog --type block --tag transition --json
pimedia catalog --type component --tag cursor --limit 20 --json

# Install editable source files directly into your project (100% offline!):
pimedia add <name> [destDir] --json
pimedia add <name> ./compositions --vars '{"title":"Launch"}' --json

# Optional: fetch latest upstream copy from GitHub (only if online refresh or large binary asset is needed):
pimedia add <name> [destDir] --remote --json
```

Notes:
- Query in **English** even when your video copy is Chinese — the catalog index (`catalog-index.json`) is indexed in English.
- `pimedia registry search` and `pimedia registry add` are aliases for `pimedia catalog` and `pimedia add`.
- Take the largest unit that fits (**block** > **component**), then customize copy, colors, and CSS variables in place rather than hand-authoring from scratch.

## Wiring Installed Items

- **Block**: Self-contained scene HTML (usually mounted or copied as a scene section with `data-start` and `data-duration`). See `references/wiring-blocks.md` and `examples/add-block.md`.
- **Component**: Reusable motion primitive or UI widget. Copy its markup, `<style>`, and `<script>` into your composition and hook its timeline into GSAP / `hf-seek`. See `references/wiring-components.md` and `examples/add-component.md`.
- **Example**: Complete multi-scene reference project (e.g. `kinetic-type`, `nyt-graph`, `product-promo`, `swiss-grid`, `vignelli`, `warm-grain`).
- Beat-synced blocks take hit times from `media_library` `action: "analyze_audio"` (or `pimedia media analyze-audio <audioPath>`) minus the block's `data-start`.

## References (Bundled Locally)

- `references/discovery.md` — Category overview & naming conventions
- `references/search.md` — Query phrasing tips & result interpretation
- `references/wiring-blocks.md` / `references/wiring-components.md` — Integration patterns
- `references/component-quality-bar.md` — Visual & deterministic quality checks
- `references/demo-html-pattern.md` / `references/placeholder-material.md` / `references/install-locations.md`
- `examples/add-block.md` / `examples/add-component.md`
