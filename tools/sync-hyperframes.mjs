#!/usr/bin/env node
/**
 * Reproducible upstream sync script for heygen-com/hyperframes -> Pi Android offline media store.
 *
 * Usage:
 *   node tools/sync-hyperframes.mjs                              # Sync latest upstream main via GitHub
 *   node tools/sync-hyperframes.mjs --ref v0.10.82               # Sync a specific git tag or commit SHA
 *   node tools/sync-hyperframes.mjs --local /path/to/hyperframes # Sync from a local git clone (offline/fast)
 *   node tools/sync-hyperframes.mjs --full-registry              # Re-pack every item in registry-bundle.json.br
 *   node tools/sync-hyperframes.mjs --esbuild /path/to/esbuild --node-path /path/to/node_modules
 *
 * Syncs with strict 1:1 upstream alignment (minimal deterministic CLI localization only):
 *   1. Registry: registry.json, catalog-index.json, registry-bundle.json.br (461+ items)
 *   2. Themes: CONTRACT.md, bold.css, editorial.css, neutral.css (verbatim)
 *   3. Official craft & spec docs: skills/hyperframes/references/* (+ types/*),
 *      skills/hyperframes-registry/{references,examples}/*, plus portable skills
 *      (skills/slideshow/*, skills/remotion-to-hyperframes/*)
 *   4. Official visual audit browser scripts (100% verbatim from packages/cli/src/commands/):
 *      motion-signature.browser.js, blank-span.browser.js, motion-sample.browser.js,
 *      layout-audit.browser.js, contrast-audit.browser.js
 *   5. Official offline runtime bundles compiled directly from upstream TypeScript:
 *      - runtime/shader-transitions.js (13 official GLSL transitions)
 *      - runtime/hf-pretext.js (@chenglou/pretext + fitTextFontSize)
 *      - runtime/hf-vfx.js (WebGL2 data-vfx-chain: fractalNoise, displacementMap, lumaMatte, noise, waveWarp)
 *      - runtime/hf-color-grading.js (WebGL data-color-grading: wheels, RGB/Hue curves, secondary HSL, 3D .cube LUTs, blur/bloom/grain)
 *      - runtime/hf-audio-fx.js (Web Audio data-fx-chain + automation graph for OfflineAudioContext)
 *      - runtime/hf-lint.mjs.br (Brotli-compressed @hyperframes/lint official rule engine)
 *   6. Upstream lockfile: app/src/main/assets/pi-media-v2/upstream-lock.json
 */

import { createHash } from "node:crypto";
import { existsSync } from "node:fs";
import { mkdir, readdir, readFile, rm, stat, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { brotliCompressSync, brotliDecompressSync, constants as zlibConstants } from "node:zlib";
import { execFileSync } from "node:child_process";

const REPO = "heygen-com/hyperframes";
const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(SCRIPT_DIR, "..");
const MEDIA_ROOT = join(ROOT, "app/src/main/assets/pi-media-v2");
const SKILLS_ROOT = join(MEDIA_ROOT, "skills");
const RUNTIME_ROOT = join(MEDIA_ROOT, "runtime");
const AUDITS_ROOT = join(RUNTIME_ROOT, "audits");
const STUDIO_EDITOR_ROOT = join(ROOT, "app/src/main/assets/studio-editor");

const DESKTOP_ONLY_HF_REFS = new Set(["plugin-installation.md", "skill-lifecycle.md"]);
const DESKTOP_ONLY_REG_REFS = new Set(["contributing.md"]);
const UPSTREAM_AUDIT_SCRIPTS = [
	"motion-signature.browser.js",
	"blank-span.browser.js",
	"motion-sample.browser.js",
	"layout-audit.browser.js",
	"contrast-audit.browser.js",
];

function parseArgs(argv) {
	const opts = { ref: "main", fullRegistry: false, local: null, esbuild: null, nodePath: null };
	for (let i = 0; i < argv.length; i++) {
		if (argv[i] === "--ref" && argv[i + 1]) opts.ref = argv[++i];
		else if (argv[i] === "--local" && argv[i + 1]) opts.local = resolve(argv[++i]);
		else if (argv[i] === "--esbuild" && argv[i + 1]) opts.esbuild = resolve(argv[++i]);
		else if (argv[i] === "--node-path" && argv[i + 1]) opts.nodePath = resolve(argv[++i]);
		else if (argv[i] === "--full-registry") opts.fullRegistry = true;
	}
	return opts;
}

function ghHeaders() {
	const h = { "User-Agent": "pi-android-hyperframes-sync" };
	if (process.env.GITHUB_TOKEN) h.Authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
	return h;
}

async function fetchJson(url) {
	const res = await fetch(url, { headers: ghHeaders() });
	if (!res.ok) throw new Error(`HTTP ${res.status} fetching ${url}`);
	return res.json();
}

async function fetchText(url) {
	const res = await fetch(url, { headers: ghHeaders() });
	if (!res.ok) throw new Error(`HTTP ${res.status} fetching ${url}`);
	return res.text();
}

function sha256(bufOrStr) {
	return createHash("sha256").update(bufOrStr).digest("hex");
}

function findEsbuild(explicitPath) {
	const candidates = [
		explicitPath,
		join(ROOT, "node_modules/.bin/esbuild"),
		"/app/applet/node_modules/.bin/esbuild",
		"esbuild",
	].filter(Boolean);
	for (const c of candidates) {
		if (c === "esbuild" || existsSync(c)) {
			try {
				execFileSync(c, ["--version"], { stdio: "ignore" });
				return c;
			} catch {
				// try next
			}
		}
	}
	throw new Error("esbuild is required to bundle upstream HyperFrames runtime scripts");
}

/**
 * Minimal, transparent, auditable localization for upstream markdown references.
 * Preserves 100% of upstream craft guidance while mapping desktop `npx hyperframes`
 * invocations to Pi Android's offline `pimedia` CLI & local `media-audio-sfx` skill.
 */
export function localizeUpstreamMarkdown(text) {
	return text
		.replace(/\*\*Running the CLI:\*\*[^\n]*plugin-cli\.mjs[^\n]*\n+/g, "")
		.replace(/\*\*Usage note:\*\*[^\n]*events --skill=[^\n]*\n+/g, "")
		.replace(/\n## Desktop handoff[\s\S]*$/g, "\n")
		.replace(/\b(?:npx\s+)?hyperframes audio\b/g, "pimedia media analyze-audio")
		.replace(/\b(?:npx\s+)?hyperframes check\b/g, "pimedia studio check")
		.replace(/\b(?:npx\s+)?hyperframes lint\b/g, "pimedia lint")
		.replace(/\b(?:npx\s+)?hyperframes render\b/g, "pimedia studio render")
		.replace(/\b(?:npx\s+)?hyperframes preview\b/g, "pimedia preview")
		.replace(/\b(?:npx\s+)?hyperframes snapshot\b/g, "pimedia still")
		.replace(/\b(?:npx\s+)?hyperframes inspect\b/g, "pimedia studio check")
		.replace(/\b(?:npx\s+)?hyperframes catalog\b/g, "pimedia catalog")
		.replace(/\b(?:npx\s+)?hyperframes add\b/g, "pimedia add")
		.replace(/\b(?:npx\s+)?hyperframes docs\b/g, "pimedia docs")
		.replace(/\b(?:npx\s+)?hyperframes timeline\b/g, "pimedia timeline")
		.replace(/\b(?:npx\s+)?hyperframes init\b/g, "pimedia init")
		.replace(/\b(?:npx\s+)?hyperframes info\b/g, "pimedia info")
		.replace(/`(?:npx\s+)?hyperframes present(?:\s+[^`]*)?`/g, "`pimedia pdf` / `pimedia still` (or standalone HTML deck)")
		.replace(/`(?:npx\s+)?hyperframes capture(?:\s+[^`]*)?`/g, "local screenshots/assets (via workspace or `media_library`)")
		.replace(/`(?:npx\s+)?hyperframes diff(?:\s+[^`]*)?`/g, "side-by-side `pimedia still --at ...` + `media_library` `frames` visual inspection")
		.replace(/\bnpx hyperframes /g, "pimedia ")
		.replace(/`\/media-use`/g, "`media-audio-sfx`")
		.replace(/\(\/media-use\)/g, "(`media-audio-sfx`)");
}

async function readLocalDirectoryFilesRecursive(absDir, relPrefix = "", out = {}) {
	if (!existsSync(absDir)) return out;
	const entries = await readdir(absDir, { withFileTypes: true });
	const TEXT_EXT = /\.(?:html|htm|css|js|mjs|cjs|json|md|txt|svg|glsl|frag|vert|ts)$/i;
	for (const entry of entries) {
		const relPath = relPrefix ? `${relPrefix}/${entry.name}` : entry.name;
		const fullPath = join(absDir, entry.name);
		if (entry.isDirectory()) {
			if (entry.name === "source") continue;
			await readLocalDirectoryFilesRecursive(fullPath, relPath, out);
		} else if (entry.isFile()) {
			if (!TEXT_EXT.test(entry.name)) continue;
			const st = await stat(fullPath);
			if (st.size > 512 * 1024) continue;
			out[relPath] = await readFile(fullPath, "utf8");
		}
	}
	return out;
}

async function syncDirectoryMarkdown(opts, ref, remoteDir, localDir, skipSet = new Set()) {
	await mkdir(localDir, { recursive: true });
	let count = 0;
	if (opts.local) {
		const srcDir = join(opts.local, remoteDir);
		if (!existsSync(srcDir)) return 0;
		const entries = await readdir(srcDir, { withFileTypes: true });
		for (const entry of entries) {
			if (entry.isFile() && entry.name.endsWith(".md") && !skipSet.has(entry.name)) {
				const raw = await readFile(join(srcDir, entry.name), "utf8");
				await writeFile(join(localDir, entry.name), localizeUpstreamMarkdown(raw), "utf8");
				count++;
			}
		}
		return count;
	}
	const entries = await fetchJson(`https://api.github.com/repos/${REPO}/contents/${remoteDir}?ref=${ref}`);
	for (const entry of entries) {
		if (entry.type === "file" && entry.name.endsWith(".md")) {
			if (skipSet.has(entry.name)) continue;
			const raw = await fetchText(entry.download_url);
			await writeFile(join(localDir, entry.name), localizeUpstreamMarkdown(raw), "utf8");
			count++;
		}
	}
	return count;
}

async function fetchDirectoryFilesRecursive(ref, repoDir, relPrefix = "", out = {}) {
	const entries = await fetchJson(`https://api.github.com/repos/${REPO}/contents/${repoDir}?ref=${ref}`);
	if (!Array.isArray(entries)) return out;
	const TEXT_EXT = /\.(?:html|htm|css|js|mjs|cjs|json|md|txt|svg|glsl|frag|vert|ts)$/i;
	for (const entry of entries) {
		const relPath = relPrefix ? `${relPrefix}/${entry.name}` : entry.name;
		if (entry.type === "dir") {
			if (entry.name === "source") continue;
			await fetchDirectoryFilesRecursive(ref, entry.path, relPath, out);
		} else if (entry.type === "file") {
			if (!TEXT_EXT.test(entry.name) || (entry.size && entry.size > 512 * 1024)) continue;
			out[relPath] = await fetchText(entry.download_url);
		}
	}
	return out;
}

async function syncRegistry(opts, ref, fullRegistry) {
	const hfSkillDir = join(SKILLS_ROOT, "hyperframes");
	const rawRegText = opts.local
		? await readFile(join(opts.local, "registry/registry.json"), "utf8")
		: await fetchText(`https://raw.githubusercontent.com/${REPO}/${ref}/registry/registry.json`);
	const reg = JSON.parse(rawRegText);
	const items = Array.isArray(reg.items) ? reg.items : [];
	if (items.length === 0) throw new Error("Upstream registry.json returned 0 items");

	const bundlePath = join(hfSkillDir, "registry-bundle.json.br");
	let existingBundle = {};
	if (!fullRegistry && existsSync(bundlePath)) {
		existingBundle = JSON.parse(brotliDecompressSync(await readFile(bundlePath)).toString("utf8"));
	}

	const catalogPath = join(hfSkillDir, "catalog-index.json");
	const existingCatalogByName = new Map();
	if (existsSync(catalogPath)) {
		const prevCat = JSON.parse(await readFile(catalogPath, "utf8"));
		if (Array.isArray(prevCat)) {
			for (const entry of prevCat) existingCatalogByName.set(entry.name, entry);
		}
	}

	const nextBundle = {};
	const toFetch = [];

	for (const item of items) {
		const prevPacked = existingBundle[item.name];
		const hasExistingFiles =
			!fullRegistry &&
			prevPacked &&
			prevPacked.files &&
			Object.keys(prevPacked.files).length > 0;
		if (hasExistingFiles) {
			nextBundle[item.name] = prevPacked;
		} else {
			toFetch.push(item);
		}
	}

	console.log(`[registry] total=${items.length}, reused=${items.length - toFetch.length}, fetching=${toFetch.length}`);

	let idx = 0;
	async function worker() {
		while (idx < toFetch.length) {
			const item = toFetch[idx++];
			const shortType = String(item.type || "").replace(/^hyperframes:/, "");
			const pluralType = shortType === "component" ? "components" : shortType === "block" ? "blocks" : "examples";
			const repoDir = `registry/${pluralType}/${item.name}`;
			const filesMap = opts.local
				? await readLocalDirectoryFilesRecursive(join(opts.local, repoDir))
				: await fetchDirectoryFilesRecursive(ref, repoDir);
			if (Object.keys(filesMap).length === 0) {
				throw new Error(`Fetched 0 files for ${repoDir}`);
			}
			nextBundle[item.name] = {
				type: item.type,
				files: filesMap,
			};
		}
	}
	await Promise.all(Array.from({ length: Math.min(8, Math.max(1, toFetch.length)) }, () => worker()));

	const nextCatalog = [];
	for (const item of items) {
		const shortType = String(item.type || "").replace(/^hyperframes:/, "");
		const pluralType = shortType === "component" ? "components" : shortType === "block" ? "blocks" : "examples";
		const prevCat = existingCatalogByName.get(item.name);
		let meta = null;
		const packed = nextBundle[item.name];
		if (packed?.files?.["registry-item.json"]) {
			try {
				meta = JSON.parse(packed.files["registry-item.json"]);
			} catch {
				meta = null;
			}
		}
		nextCatalog.push({
			name: item.name,
			type: shortType,
			title: meta?.title || prevCat?.title || item.name,
			description: meta?.description || prevCat?.description || "",
			tags: Array.isArray(meta?.tags) ? meta.tags : Array.isArray(prevCat?.tags) ? prevCat.tags : [],
			href: prevCat?.href || `/catalog/${pluralType}/${item.name}`,
			preview:
				prevCat?.preview ||
				`https://static.heygen.ai/hyperframes-oss/docs/images/catalog/${pluralType}/${item.name}.png`,
		});
	}

	nextCatalog.sort((a, b) => a.name.localeCompare(b.name));

	await writeFile(join(hfSkillDir, "registry.json"), rawRegText, "utf8");
	await writeFile(catalogPath, `${JSON.stringify(nextCatalog, null, 2)}\n`, "utf8");

	const bundleJson = JSON.stringify(nextBundle);
	const compressed = brotliCompressSync(Buffer.from(bundleJson, "utf8"), {
		params: { [zlibConstants.BROTLI_PARAM_QUALITY]: 11 },
	});
	await writeFile(bundlePath, compressed);

	return {
		total: items.length,
		fetched: toFetch.length,
		bundleBytes: compressed.length,
	};
}

async function syncThemes(opts, ref) {
	const themesDir = join(SKILLS_ROOT, "hyperframes/themes");
	await mkdir(themesDir, { recursive: true });
	const synced = [];
	if (opts.local) {
		const srcDir = join(opts.local, "themes");
		for (const entry of (await readdir(srcDir, { withFileTypes: true })).sort((a, b) => a.name.localeCompare(b.name))) {
			if (!entry.isFile()) continue;
			const content = await readFile(join(srcDir, entry.name), "utf8");
			await writeFile(join(themesDir, entry.name), content, "utf8");
			synced.push(entry.name);
		}
		return synced;
	}
	const entries = await fetchJson(`https://api.github.com/repos/${REPO}/contents/themes?ref=${ref}`);
	for (const entry of entries) {
		if (entry.type !== "file") continue;
		const content = await fetchText(entry.download_url);
		await writeFile(join(themesDir, entry.name), content, "utf8");
		synced.push(entry.name);
	}
	return synced;
}

async function syncAuditScripts(opts, ref) {
	await mkdir(AUDITS_ROOT, { recursive: true });
	const checksums = {};
	for (const name of UPSTREAM_AUDIT_SCRIPTS) {
		const src = opts.local
			? await readFile(join(opts.local, "packages/cli/src/commands", name), "utf8")
			: await fetchText(`https://raw.githubusercontent.com/${REPO}/${ref}/packages/cli/src/commands/${name}`);
		await writeFile(join(AUDITS_ROOT, name), src, "utf8");
		checksums[name] = { bytes: Buffer.byteLength(src, "utf8"), sha256: sha256(src).slice(0, 16) };
	}
	return checksums;
}

function runEsbuild(esbuildBin, args, nodePath) {
	const env = { ...process.env };
	if (nodePath) env.NODE_PATH = nodePath;
	execFileSync(esbuildBin, args, { stdio: "inherit", env });
}

async function syncShaderTransitions(opts, ref, esbuildBin) {
	await mkdir(RUNTIME_ROOT, { recursive: true });
	const readUpstream = async (rel) =>
		opts.local
			? readFile(join(opts.local, "packages/shader-transitions/src", rel), "utf8")
			: fetchText(`https://raw.githubusercontent.com/${REPO}/${ref}/packages/shader-transitions/src/${rel}`);

	const [commonTs, registryTs, webglTs, seamTs] = await Promise.all([
		readUpstream("shaders/common.ts"),
		readUpstream("shaders/registry.ts"),
		readUpstream("webgl.ts"),
		readUpstream("seamTransitionLoop.ts"),
	]);

	const tmpDir = join(ROOT, ".tmp-shader-build");
	await mkdir(join(tmpDir, "shaders"), { recursive: true });
	await writeFile(join(tmpDir, "shaders/common.ts"), commonTs, "utf8");
	await writeFile(join(tmpDir, "shaders/registry.ts"), registryTs, "utf8");
	await writeFile(join(tmpDir, "webgl.ts"), webglTs, "utf8");
	await writeFile(join(tmpDir, "seamTransitionLoop.ts"), seamTs, "utf8");
	await writeFile(
		join(tmpDir, "entry.ts"),
		[
			'export { vertSrc, H, NQ } from "./shaders/common.js";',
			'export { SHADER_NAMES, getFragSource, type ShaderName } from "./shaders/registry.js";',
			'export { DEFAULT_WIDTH, DEFAULT_HEIGHT, DEFAULT_ACCENT_COLORS, createContext, setupQuad, createProgram, createProgramWithVertex, createTexture, uploadTextureSource, renderShader, type AccentColors } from "./webgl.js";',
			'export { playSeamTransitionLoop, type SeamTransitionFrameSource, type SeamTransitionLoopHandle, type SeamTransitionLoopOptions } from "./seamTransitionLoop.js";',
		].join("\n"),
		"utf8",
	);

	const outFile = join(RUNTIME_ROOT, "shader-transitions.js");
	runEsbuild(
		esbuildBin,
		[
			join(tmpDir, "entry.ts"),
			"--bundle",
			"--format=iife",
			"--global-name=HyperFramesShaderTransitions",
			"--platform=browser",
			"--target=es2020",
			`--outfile=${outFile}`,
		],
		opts.nodePath,
	);
	await rm(tmpDir, { recursive: true, force: true });

	const bundled = await readFile(outFile, "utf8");
	const header = `/* Auto-generated by tools/sync-hyperframes.mjs from ${REPO}@${ref} packages/shader-transitions/src */\n`;
	const finalCode = header + bundled;
	await writeFile(outFile, finalCode, "utf8");

	const shaderNames = [...registryTs.matchAll(/^\s*"([a-z0-9-]+)"\s*:\s*\{/gm)].map((m) => m[1]);
	return {
		shaderCount: shaderNames.length,
		shaderNames,
		bytes: Buffer.byteLength(finalCode, "utf8"),
		sha256: sha256(finalCode).slice(0, 16),
	};
}

async function bundleLocalCoreRuntimes(opts, ref, esbuildBin) {
	if (!opts.local) return null;
	await mkdir(RUNTIME_ROOT, { recursive: true });
	const tmpDir = join(ROOT, ".tmp-hf-runtime-build");
	await mkdir(tmpDir, { recursive: true });
	const up = opts.local;

	const specs = [
		{
			key: "pretext",
			file: "hf-pretext.js",
			globalName: "__piHfPretext",
			format: "iife",
			entry: [
				`export { pretext } from ${JSON.stringify(join(up, "packages/core/src/text/pretext.ts"))};`,
				`export { fitTextFontSize } from ${JSON.stringify(join(up, "packages/core/src/text/fitTextFontSize.ts"))};`,
			].join("\n"),
		},
		{
			key: "vfx",
			file: "hf-vfx.js",
			globalName: "__piHfVfx",
			format: "iife",
			entry: [
				`export { initVfx, paintVfx, rebuildLostVfx } from ${JSON.stringify(join(up, "packages/core/src/runtime/vfx.ts"))};`,
				`export { waitForPendingSeekCompletions } from ${JSON.stringify(join(up, "packages/core/src/runtime/adapters/seek-dispatch.ts"))};`,
			].join("\n"),
		},
		{
			key: "colorGrading",
			file: "hf-color-grading.js",
			globalName: "__piHfColorGrading",
			format: "iife",
			entry: [
				`export { installAuthoredOpacityCapture, createColorGradingRuntime } from ${JSON.stringify(join(up, "packages/core/src/runtime/colorGrading.ts"))};`,
			].join("\n"),
		},
		{
			key: "audioFx",
			file: "hf-audio-fx.js",
			globalName: "__piHfAudioFx",
			format: "iife",
			entry: [
				`export { parseAudioFxChain, HF_AUDIO_FX_ATTR } from ${JSON.stringify(join(up, "packages/core/src/audioFx.ts"))};`,
				`export { parseAutomation, resolveAutomation, gainedVolumePoints, VOLUME_RANGE, HF_AUDIO_AUTOMATION_ATTR } from ${JSON.stringify(join(up, "packages/core/src/audioAutomation.ts"))};`,
				`export { buildFxChain, chainNeedsWorklets, ensureAudioFxWorklets } from ${JSON.stringify(join(up, "packages/core/src/audio/audioFxGraph.ts"))};`,
				`export { scheduleChainAutomation, scheduleParamLane, volumeLane } from ${JSON.stringify(join(up, "packages/core/src/audio/audioFxAutomation.ts"))};`,
				`export { clampAudioGain } from ${JSON.stringify(join(up, "packages/core/src/audioGain.ts"))};`,
			].join("\n"),
		},
		{
			key: "lint",
			file: "hf-lint.mjs",
			brotli: true,
			format: "esm",
			entry: `export { lintHyperframeHtml, lintMediaUrls, shouldBlockRender } from ${JSON.stringify(join(up, "packages/lint/src/browser.ts"))};`,
		},
		{
			key: "hyperframeRuntime",
			file: "hyperframe.runtime.iife.js",
			outDir: STUDIO_EDITOR_ROOT,
			brotli: true,
			format: "iife",
			defines: { console: "globalThis.console" },
			entry: [
				`import ${JSON.stringify(join(up, "packages/core/src/runtime/entry.ts"))};`,
				`import { hitTestAt } from ${JSON.stringify(join(up, "packages/core/src/runtime/hitTest.ts"))};`,
				`(globalThis as any).__hfHitTestAt = hitTestAt;`,
			].join("\n"),
		},
		{
			key: "studioCore",
			file: "hf-studio-core.js",
			outDir: STUDIO_EDITOR_ROOT,
			bareV8Polyfill: true,
			cryptoShim: true,
			globalName: "__piHfStudioCore",
			format: "iife",
			entry: [
				`import { openComposition } from ${JSON.stringify(join(up, "packages/sdk/src/index.ts"))};`,
				`import { HF_COLOR_GRADING_PRESETS, HF_COLOR_GRADING_PALETTES } from ${JSON.stringify(join(up, "packages/core/src/colorGrading.ts"))};`,
				`import { HF_VFX } from ${JSON.stringify(join(up, "packages/core/src/vfx.ts"))};`,
				`import { HF_AUDIO_FX } from ${JSON.stringify(join(up, "packages/core/src/audioFx.ts"))};`,
				`import { HF_AUDIO_FX_PRESETS } from ${JSON.stringify(join(up, "packages/core/src/audioFxPresets.ts"))};`,
				`import { buildCaptionModel as _buildCapModel } from ${JSON.stringify(join(up, "packages/studio/src/captions/parser.ts"))};`,
				`import { generateCaptionHtml as _genCapHtml } from ${JSON.stringify(join(up, "packages/studio/src/captions/generator.ts"))};`,
				`import { simplifyGestureSamples as _simplifyGesture } from ${JSON.stringify(join(up, "packages/studio/src/utils/rdpSimplify.ts"))};`,
				`import { fitEasesFromVelocity as _fitEases } from ${JSON.stringify(join(up, "packages/studio/src/utils/velocityEaseFitter.ts"))};`,
				`export { openComposition };`,
				`export { splitElementInHtml, trimElementInHtml, wrapElementsInHtml, unwrapElementsFromHtml, relinkSplitHalvesInHtml } from ${JSON.stringify(join(up, "packages/studio-server/src/helpers/sourceMutation.ts"))};`,
				`export { duplicateElementInHtml } from ${JSON.stringify(join(up, "packages/studio-server/src/helpers/duplicateElement.ts"))};`,
				`export { applyFreezeFrameToHtml, freezeFrameMediaTime, readFreezeSource } from ${JSON.stringify(join(up, "packages/studio-server/src/helpers/freezeFrame.ts"))};`,
				`export { parseGsapScriptAcorn } from ${JSON.stringify(join(up, "packages/parsers/src/gsapParserAcorn.ts"))};`,
				`export { extractTranscript } from ${JSON.stringify(join(up, "packages/studio/src/captions/parser.ts"))};`,
				`let _activeComp = null;`,
				`let _activeHtml = null;`,
				`function _findRootHfId(comp) {`,
				`  const els = comp.getElements();`,
				`  const byComp = els.find((e) => e.attributes && e.attributes["data-composition-id"]);`,
				`  if (byComp) return byComp.scopedId || byComp.id;`,
				`  const byRoot = els.find((e) => e.attributes && e.attributes.id === "root");`,
				`  return byRoot ? (byRoot.scopedId || byRoot.id) : null;`,
				`}`,
				`function _resolveId(comp, ref) {`,
				`  if (ref === null || ref === undefined || ref === "") return null;`,
				`  if (ref === "__root__") return _findRootHfId(comp);`,
				`  if (comp.getElement(ref)) return ref;`,
				`  const domKey = String(ref).replace(/^#/, "");`,
				`  const hit = comp.getElements().find((e) => e.attributes && e.attributes.id === domKey);`,
				`  return hit ? (hit.scopedId || hit.id) : ref;`,
				`}`,
				`function _resolveOp(comp, raw) {`,
				`  if (!raw || typeof raw !== "object") return raw;`,
				`  const op = Object.assign({}, raw);`,
				`  if (typeof op.target === "string") op.target = _resolveId(comp, op.target);`,
				`  else if (Array.isArray(op.target)) op.target = op.target.map((t) => _resolveId(comp, t)).filter(Boolean);`,
				`  if (typeof op.parent === "string") op.parent = _resolveId(comp, op.parent);`,
				`  if (Array.isArray(op.entries)) op.entries = op.entries.map((e) => Object.assign({}, e, { target: _resolveId(comp, e.target) }));`,
				`  return op;`,
				`}`,
				`function _ensureGsapScriptBlock(html) {`,
				`  if (/<script(?![^>]*\\bsrc=)(?![^>]*\\btype=)[^>]*>[\\s\\S]*?gsap\\.timeline/i.test(html)) return html;`,
				`  const idMatch = html.match(/data-composition-id\\s*=\\s*["']([^"']+)["']/i);`,
				`  const cid = idMatch ? idMatch[1] : "main";`,
				`  const block = "\\n<script>\\nwindow.__timelines = window.__timelines || {};\\nconst tl = gsap.timeline({ paused: true });\\nwindow.__timelines[" + JSON.stringify(cid) + "] = tl;\\n</script>\\n";`,
				`  const idx = html.lastIndexOf("</body>");`,
				`  return idx >= 0 ? (html.slice(0, idx) + block + html.slice(idx)) : (html + block);`,
				`}`,
				`async function _ensureSession(html) {`,
				`  if (!_activeComp || _activeHtml !== html) {`,
				`    await openSdkSession(html);`,
				`  }`,
				`  return _activeComp;`,
				`}`,
				`export async function openSdkSession(html) {`,
				`  if (_activeComp) { try { _activeComp.dispose(); } catch (_) {} _activeComp = null; }`,
				`  const comp = await openComposition(html, { history: false });`,
				`  _activeComp = comp;`,
				`  _activeHtml = comp.serialize();`,
				`  return { html: _activeHtml, rootHfId: _findRootHfId(comp) };`,
				`}`,
				`export async function dispatchSdkOps(html, ops) {`,
				`  try {`,
				`    const list = Array.isArray(ops) ? ops : [];`,
				`    const needsScript = list.some((o) => o && (o.type === "addGsapTween" || o.type === "addWithKeyframes" || o.type === "addLabel"));`,
				`    const preparedHtml = needsScript ? _ensureGsapScriptBlock(html) : html;`,
				`    const comp = await _ensureSession(preparedHtml);`,
				`    const resolved = list.map((o) => _resolveOp(comp, o));`,
				`    comp.batch(() => {`,
				`      for (const op of resolved) {`,
				`        comp.dispatch(op);`,
				`      }`,
				`    });`,
				`    _activeHtml = comp.serialize();`,
				`    return { ok: true, html: _activeHtml };`,
				`  } catch (err) {`,
				`    return { ok: false, html, error: String(err && err.message ? err.message : err) };`,
				`  }`,
				`}`,
				`export async function canSdkOp(html, op) {`,
				`  try {`,
				`    const comp = await _ensureSession(html);`,
				`    return comp.can(_resolveOp(comp, op));`,
				`  } catch (err) {`,
				`    return { ok: false, code: "E_INTERNAL", message: String(err && err.message ? err.message : err) };`,
				`  }`,
				`}`,
				`export async function querySdkSession(html, fps) {`,
				`  try {`,
				`    const comp = await _ensureSession(html);`,
				`    const safeFps = Number(fps) > 0 ? Number(fps) : 30;`,
				`    const syncOffsets = {};`,
				`    for (const el of comp.getElements()) {`,
				`      const id = el.scopedId || el.id;`,
				`      const off = comp.syncOffset(id, safeFps);`,
				`      if (off !== null && off !== 0) syncOffsets[id] = off;`,
				`    }`,
				`    return {`,
				`      ok: true,`,
				`      rootHfId: _findRootHfId(comp),`,
				`      variables: comp.getVariableDeclarations(),`,
				`      variableValues: comp.getVariableValues(),`,
				`      variableUsage: comp.getVariableUsage(),`,
				`      timings: comp.getElementTimings(),`,
				`      syncOffsets,`,
				`    };`,
				`  } catch (err) {`,
				`    return { ok: false, error: String(err && err.message ? err.message : err) };`,
				`  }`,
				`}`,
				`export async function syncClipAction(html, action, target) {`,
				`  try {`,
				`    const comp = await _ensureSession(html);`,
				`    const id = _resolveId(comp, target);`,
				`    if (!id) return { ok: false, html, error: "target_not_found" };`,
				`    if (action === "moveIntoSync") comp.moveIntoSync(id);`,
				`    else if (action === "slipIntoSync") comp.slipIntoSync(id);`,
				`    else return { ok: false, html, error: "unknown_action" };`,
				`    _activeHtml = comp.serialize();`,
				`    return { ok: true, html: _activeHtml };`,
				`  } catch (err) {`,
				`    return { ok: false, html, error: String(err && err.message ? err.message : err) };`,
				`  }`,
				`}`,
				`export function closeSdkSession() {`,
				`  if (_activeComp) { try { _activeComp.dispose(); } catch (_) {} }`,
				`  _activeComp = null;`,
				`  _activeHtml = null;`,
				`  return true;`,
				`}`,
				`export function getOfficialRegistries() {`,
				`  return {`,
				`    colorPresets: HF_COLOR_GRADING_PRESETS.map((p) => ({ id: p.id, label: p.label, adjust: p.adjust || null, details: p.details || null, effects: p.effects || null, palette: p.palette || null })),`,
				`    colorPalettes: HF_COLOR_GRADING_PALETTES.map((p) => ({ id: p.id, label: p.label, group: p.group || "", colors: p.colors || [] })),`,
				`    vfxEffects: HF_VFX.map((v) => ({ id: v.id, label: v.label, capture: v.capture, params: v.params })),`,
				`    audioFxEffects: HF_AUDIO_FX.map((a) => ({ id: a.id, label: a.label, group: a.group, description: a.description, params: a.params })),`,
				`    audioFxPresets: HF_AUDIO_FX_PRESETS.map((p) => ({ id: p.id, family: p.family, label: p.label, description: p.description, nodes: p.nodes })),`,
				`  };`,
				`}`,
				`export function fitGestureMotionPath(samples, totalDuration, epsilon = 4) {`,
				`  const map = _simplifyGesture(samples, totalDuration, epsilon);`,
				`  const kfs = Array.from(map.entries()).map(([percentage, properties]) => ({ percentage, properties }));`,
				`  return _fitEases(kfs, samples, totalDuration);`,
				`}`,
				`export function buildAndGenerateCaptionHtml(opts) {`,
				`  const words = Array.isArray(opts?.words) ? opts.words : [];`,
				`  const width = Number(opts?.width) || 1080;`,
				`  const height = Number(opts?.height) || 1920;`,
				`  const duration = Number(opts?.duration) || 5;`,
				`  const wordsPerGroup = Number(opts?.wordsPerGroup) || 5;`,
				`  const model = _buildCapModel(words, { width, height, duration, wordsPerGroup });`,
				`  const styleOverride = opts?.styleOverride && typeof opts.styleOverride === "object" ? opts.styleOverride : null;`,
				`  const containerOverride = opts?.containerOverride && typeof opts.containerOverride === "object" ? opts.containerOverride : null;`,
				`  const animPreset = typeof opts?.animationPreset === "string" ? opts.animationPreset : null;`,
				`  if (styleOverride || containerOverride || animPreset) {`,
				`    for (const grp of model.groups.values()) {`,
				`      if (styleOverride) Object.assign(grp.style, styleOverride);`,
				`      if (containerOverride) Object.assign(grp.containerStyle, containerOverride);`,
				`      if (animPreset && grp.animations?.entrance) grp.animations.entrance.preset = animPreset;`,
				`    }`,
				`  }`,
				`  return _genCapHtml(model);`,
				`}`,
			].join("\n"),
		},
	];

	const BARE_V8_SHIM = [
		`(function(g){`,
		`  if(typeof g.globalThis==="undefined")g.globalThis=g;`,
		`  var ch="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=";`,
		`  if(typeof g.btoa!=="function"){g.btoa=function(s){s=String(s);var o="";for(var i=0;i<s.length;i+=3){var a=s.charCodeAt(i)&255,h2=i+1<s.length,h3=i+2<s.length,b=h2?s.charCodeAt(i+1)&255:0,c=h3?s.charCodeAt(i+2)&255:0,n=(a<<16)|(b<<8)|c;o+=ch[(n>>18)&63]+ch[(n>>12)&63]+(h2?ch[(n>>6)&63]:"=")+(h3?ch[n&63]:"=");}return o;};}`,
		`  if(typeof g.atob!=="function"){g.atob=function(s){s=String(s).replace(/[\\t\\n\\f\\r ]+/g,"");var o="";for(var i=0;i<s.length;i+=4){var a=ch.indexOf(s[i]),b=ch.indexOf(s[i+1]),c=ch.indexOf(s[i+2]),d=ch.indexOf(s[i+3]),n=(a<<18)|(b<<12)|((c&63)<<6)|(d&63);o+=String.fromCharCode((n>>16)&255);if(c!==64&&c!==-1)o+=String.fromCharCode((n>>8)&255);if(d!==64&&d!==-1)o+=String.fromCharCode(n&255);}return o;};}`,
		`  if(typeof g.TextEncoder!=="function"){g.TextEncoder=function(){};g.TextEncoder.prototype.encode=function(s){s=String(s);var o=[];for(var i=0;i<s.length;i++){var c=s.charCodeAt(i);if(c<128)o.push(c);else if(c<2048)o.push(192|(c>>6),128|(c&63));else if(c>=55296&&c<=56319&&i+1<s.length){var cp=65536+(((c&1023)<<10)|(s.charCodeAt(++i)&1023));o.push(240|(cp>>18),128|((cp>>12)&63),128|((cp>>6)&63),128|(cp&63));}else o.push(224|(c>>12),128|((c>>6)&63),128|(c&63));}return new Uint8Array(o);};}`,
		`  if(typeof g.TextDecoder!=="function"){g.TextDecoder=function(){};g.TextDecoder.prototype.decode=function(buf){if(!buf)return"";var b=buf instanceof Uint8Array?buf:new Uint8Array(buf.buffer||buf,buf.byteOffset||0,buf.byteLength||buf.length||0),o="",i=0;while(i<b.length){var x=b[i++];if(x<128)o+=String.fromCharCode(x);else if((x&224)===192&&i<b.length)o+=String.fromCharCode(((x&31)<<6)|(b[i++]&63));else if((x&240)===224&&i+1<b.length)o+=String.fromCharCode(((x&15)<<12)|((b[i++]&63)<<6)|(b[i++]&63));else if((x&248)===240&&i+2<b.length){var cp=(((x&7)<<18)|((b[i++]&63)<<12)|((b[i++]&63)<<6)|(b[i++]&63))-65536;o+=String.fromCharCode(55296|(cp>>10),56320|(cp&1023));}else o+="\\ufffd";}return o;};}`,
		`  if(typeof g.structuredClone!=="function"){g.structuredClone=function(v){if(v===null||typeof v!=="object")return v;if(Array.isArray(v))return v.map(g.structuredClone);if(v instanceof Map){var m=new Map();v.forEach(function(val,k){m.set(g.structuredClone(k),g.structuredClone(val));});return m;}if(v instanceof Set){var s=new Set();v.forEach(function(val){s.add(g.structuredClone(val));});return s;}var o={};for(var k in v){if(Object.prototype.hasOwnProperty.call(v,k))o[k]=g.structuredClone(v[k]);}return o;};}`,
		`})(typeof globalThis!=="undefined"?globalThis:this);\n`,
	].join("\n");

	const cryptoShimPath = join(tmpDir, "node-crypto-shim.js");
	await writeFile(
		cryptoShimPath,
		[
			`export function createHash() {`,
			`  let acc = "";`,
			`  return { update(v) { acc += String(v); return this; }, digest() { let h = 2166136261; for (let i = 0; i < acc.length; i++) { h ^= acc.charCodeAt(i); h = Math.imul(h, 16777619); } return (h >>> 0).toString(16).padStart(16, "0"); } };`,
			`}`,
			`export function randomBytes(n) {`,
			`  const b = new Uint8Array(n); for (let i = 0; i < n; i++) b[i] = Math.floor(Math.random() * 256);`,
			`  return { toString() { return Array.from(b, (x) => x.toString(16).padStart(2, "0")).join(""); } };`,
			`}`,
		].join("\n"),
		"utf8",
	);

	const meta = {};
	try {
		for (const s of specs) {
			const destDir = s.outDir || RUNTIME_ROOT;
			await mkdir(destDir, { recursive: true });
			const entryPath = join(tmpDir, `entry-${s.key}.ts`);
			await writeFile(entryPath, s.entry, "utf8");
			const outRawPath = s.brotli ? join(tmpDir, s.file) : join(destDir, s.file);
			const args = [
				entryPath,
				"--bundle",
				"--minify",
				`--format=${s.format}`,
				"--platform=browser",
				"--target=es2020",
				"--legal-comments=none",
				`--outfile=${outRawPath}`,
			];
			if (s.globalName) args.push(`--global-name=${s.globalName}`);
			if (s.cryptoShim) args.push(`--alias:node:crypto=${cryptoShimPath}`);
			if (s.defines) {
				for (const [k, v] of Object.entries(s.defines)) args.push(`--define:${k}=${v}`);
			}
			runEsbuild(esbuildBin, args, opts.nodePath);
			const header = `/* Auto-generated by tools/sync-hyperframes.mjs from ${REPO}@${ref} */\n` +
				(s.bareV8Polyfill ? BARE_V8_SHIM : "");
			const rawCode = header + (await readFile(outRawPath, "utf8"));
			if (s.brotli) {
				const br = brotliCompressSync(Buffer.from(rawCode, "utf8"), {
					params: { [zlibConstants.BROTLI_PARAM_QUALITY]: 11 },
				});
				const brPath = join(destDir, `${s.file}.br`);
				await writeFile(brPath, br);
				meta[s.key] = {
					file: s.outDir ? `../studio-editor/${s.file}.br` : `${s.file}.br`,
					rawBytes: Buffer.byteLength(rawCode, "utf8"),
					brotliBytes: br.length,
					sha256: sha256(br).slice(0, 16),
				};
			} else {
				await writeFile(outRawPath, rawCode, "utf8");
				meta[s.key] = {
					file: s.outDir ? `../studio-editor/${s.file}` : s.file,
					bytes: Buffer.byteLength(rawCode, "utf8"),
					sha256: sha256(rawCode).slice(0, 16),
				};
			}
		}
	} finally {
		await rm(tmpDir, { recursive: true, force: true });
	}
	return meta;
}

async function syncPortableSkill(opts, ref, skillName) {
	const targetDir = join(SKILLS_ROOT, skillName);
	await mkdir(targetDir, { recursive: true });
	let count = 0;
	if (opts.local) {
		const srcSkillMd = join(opts.local, "skills", skillName, "SKILL.md");
		if (existsSync(srcSkillMd)) {
			const raw = await readFile(srcSkillMd, "utf8");
			await writeFile(join(targetDir, "SKILL.md"), localizeUpstreamMarkdown(raw), "utf8");
			count++;
		}
		count += await syncDirectoryMarkdown(
			opts,
			ref,
			`skills/${skillName}/references`,
			join(targetDir, "references"),
		);
		const srcScriptsDir = join(opts.local, "skills", skillName, "scripts");
		if (existsSync(srcScriptsDir)) {
			const entries = await readdir(srcScriptsDir, { withFileTypes: true });
			const pyFiles = entries.filter((e) => e.isFile() && e.name.endsWith(".py"));
			if (pyFiles.length > 0) {
				const outScriptsDir = join(targetDir, "scripts");
				await mkdir(outScriptsDir, { recursive: true });
				for (const f of pyFiles) {
					const raw = await readFile(join(srcScriptsDir, f.name), "utf8");
					await writeFile(join(outScriptsDir, f.name), raw, "utf8");
					count++;
				}
			}
		}
	}
	return count;
}

async function main() {
	const opts = parseArgs(process.argv.slice(2));
	let pinnedSha;
	let tag;
	if (opts.local) {
		pinnedSha = execFileSync("git", ["-C", opts.local, "rev-parse", "HEAD"], { encoding: "utf8" }).trim();
		tag = execFileSync("git", ["-C", opts.local, "tag", "--sort=-v:refname"], { encoding: "utf8" })
			.trim()
			.split("\n")[0] || opts.ref;
	} else {
		const [commitInfo, latestRelease] = await Promise.all([
			fetchJson(`https://api.github.com/repos/${REPO}/commits/${opts.ref}`),
			fetchJson(`https://api.github.com/repos/${REPO}/releases/latest`).catch(() => ({ tag_name: "unknown" })),
		]);
		pinnedSha = commitInfo.sha;
		tag = latestRelease.tag_name || opts.ref;
	}
	console.log(`Syncing ${REPO} @ ${pinnedSha.slice(0, 12)} (release: ${tag}, mode: ${opts.local ? "local" : "remote"})`);

	const esbuildBin = findEsbuild(opts.esbuild);
	const registry = await syncRegistry(opts, pinnedSha, opts.fullRegistry);
	const themes = await syncThemes(opts, pinnedSha);

	const hfRefsCount = await syncDirectoryMarkdown(
		opts,
		pinnedSha,
		"skills/hyperframes/references",
		join(SKILLS_ROOT, "hyperframes/references"),
		DESKTOP_ONLY_HF_REFS,
	);
	const hfTypesCount = await syncDirectoryMarkdown(
		opts,
		pinnedSha,
		"skills/hyperframes/references/types",
		join(SKILLS_ROOT, "hyperframes/references/types"),
	);
	const regRefsCount = await syncDirectoryMarkdown(
		opts,
		pinnedSha,
		"skills/hyperframes-registry/references",
		join(SKILLS_ROOT, "hyperframes-registry/references"),
		DESKTOP_ONLY_REG_REFS,
	);
	const regExCount = await syncDirectoryMarkdown(
		opts,
		pinnedSha,
		"skills/hyperframes-registry/examples",
		join(SKILLS_ROOT, "hyperframes-registry/examples"),
	);
	const slideshowCount = await syncPortableSkill(opts, pinnedSha, "slideshow");
	const remotionCount = await syncPortableSkill(opts, pinnedSha, "remotion-to-hyperframes");

	const lutsRaw = opts.local
		? await readFile(join(opts.local, "skills/media-use/luts/index.json"), "utf8")
		: await fetchText(`https://raw.githubusercontent.com/${REPO}/${pinnedSha}/skills/media-use/luts/index.json`);
	await writeFile(join(SKILLS_ROOT, "media-audio-sfx/luts/index.json"), lutsRaw, "utf8");

	const audits = await syncAuditScripts(opts, pinnedSha);
	const shaders = await syncShaderTransitions(opts, pinnedSha, esbuildBin);
	const coreRuntimes = await bundleLocalCoreRuntimes(opts, pinnedSha, esbuildBin);

	const lock = {
		repo: REPO,
		releaseTag: tag,
		commit: pinnedSha,
		syncedAt: new Date().toISOString(),
		registry,
		themes,
		references: {
			hyperframes: hfRefsCount,
			hyperframesTypes: hfTypesCount,
			hyperframesRegistry: regRefsCount,
			hyperframesRegistryExamples: regExCount,
			slideshow: slideshowCount,
			remotionToHyperframes: remotionCount,
		},
		runtime: {
			shaderTransitions: shaders,
			...(coreRuntimes || {}),
			audits,
		},
		notes: [
			"style-sampling is intentionally omitted: upstream templates are HeyGen Pro cloud-gated and absent from the OSS repo.",
			"plugin-installation.md, skill-lifecycle.md, and contributing.md are desktop/OSS-PR docs and omitted.",
			"reverse-any-video and media-audio-sfx references keep Pi Android native Media3/MediaStore localization.",
		],
	};

	await writeFile(join(MEDIA_ROOT, "upstream-lock.json"), `${JSON.stringify(lock, null, 2)}\n`, "utf8");
	console.log("\n=== SYNC COMPLETE ===");
	console.log(JSON.stringify(lock, null, 2));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	main().catch((err) => {
		console.error(err);
		process.exit(1);
	});
}
