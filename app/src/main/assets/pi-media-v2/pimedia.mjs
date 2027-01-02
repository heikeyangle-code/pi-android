/**
 * pimedia — Zero-dependency dual-system (PRoot Ubuntu + native Termux) CLI
 * for Pi Android native MediaStore, 3-Tier Media3 Hardware + HyperFrames Studio,
 * 100% offline 461-item HyperFrames registry (catalog-index.json + registry-bundle.json.br),
 * 3 official CSS themes, 19 bundled offline SFX MP3s, and bundled @hyperframes/lint.
 */
import { createHash } from "node:crypto";
import { existsSync, realpathSync, statSync } from "node:fs";
import { copyFile, mkdir, readdir, readFile, rm, writeFile } from "node:fs/promises";
import { homedir, tmpdir } from "node:os";
import { basename, dirname, isAbsolute, join, relative, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { brotliDecompressSync } from "node:zlib";

export const BOOLEAN_FLAGS = new Set([
	"favorite",
	"favoriteOnly",
	"exact",
	"save",
	"overwrite",
	"force",
	"flat",
	"no-overwrite",
	"sheet",
	"strip",
	"stripAll",
	"in-place",
	"inPlace",
	"no-beats",
	"beat-aligned",
	"beatAligned",
	"timeline",
	"summary",
	"full",
	"remote",
	"offline",
	"json",
	"landscape",
	"no-cache",
	"no-end",
	"no-clipboard",
	"human-friendly",
	"background",
	"since-agent",
	"since-ai",
	"dry-run",
	"snapshots",
	"review",
	"all",
	"help",
	"h",
]);

function isOptionToken(token) {
	if (!token || token === "-") return false;
	if (token.startsWith("--")) return true;
	// Treat `-o`, `-h` as short flags, NOT negative numbers like `-1` or `-2.5`.
	return /^-[a-zA-Z]/.test(token);
}

function parseBoolLiteral(val) {
	const s = String(val).trim().toLowerCase();
	if (s === "true" || s === "1" || s === "yes") return true;
	if (s === "false" || s === "0" || s === "no") return false;
	return Boolean(val);
}

export function parseFlags(argv) {
	const pos = [];
	const flags = {};
	for (let i = 0; i < argv.length; i++) {
		const a = argv[i];
		if (a === "--") {
			pos.push(...argv.slice(i + 1));
			break;
		}
		if (a.startsWith("--") && a.length > 2) {
			const eq = a.indexOf("=");
			if (eq > 0) {
				const key = a.slice(2, eq);
				const val = a.slice(eq + 1);
				flags[key] = BOOLEAN_FLAGS.has(key) ? parseBoolLiteral(val) : val;
			} else {
				const key = a.slice(2);
				if (BOOLEAN_FLAGS.has(key)) {
					flags[key] = true;
				} else if (i + 1 < argv.length && !isOptionToken(argv[i + 1])) {
					flags[key] = argv[++i];
				} else {
					flags[key] = true;
				}
			}
		} else if (a === "-o" && i + 1 < argv.length && !isOptionToken(argv[i + 1])) {
			flags.out = argv[++i];
		} else if (a === "-h") {
			flags.help = true;
		} else {
			pos.push(a);
		}
	}
	return { pos, flags };
}

/**
 * Parse a time/duration argument into non-negative integer milliseconds.
 * Supports: "1500ms", "1.5s", "2m", "1m30s", "01:02.5", or bare numbers.
 * - defaultUnit="auto" (for --at): bare numbers < 100 are treated as seconds; >= 100 as ms.
 * - defaultUnit="ms" (for --duration): bare numbers are treated as ms.
 */
export function parseDurationMs(raw, defaultUnit = "auto", flagName = "time") {
	if (raw === undefined || raw === null || raw === "") return undefined;
	if (typeof raw === "boolean") {
		throw new Error(`Invalid --${flagName} value: missing time argument`);
	}
	const str = String(raw).trim().toLowerCase();
	if (!str) return undefined;

	// mm:ss(.ms) or hh:mm:ss(.ms)
	if (/^\d+:\d+(?::\d+)?(?:\.\d+)?$/.test(str)) {
		const parts = str.split(":").map(Number);
		if (parts.some((n) => !Number.isFinite(n) || n < 0)) {
			throw new Error(`Invalid --${flagName} value: ${raw}`);
		}
		const seconds = parts.length === 3 ? parts[0] * 3600 + parts[1] * 60 + parts[2] : parts[0] * 60 + parts[1];
		return Math.round(seconds * 1000);
	}

	// Compound e.g. "1m30s" or "1m30.5s"
	const compound = /^(\d+(?:\.\d+)?)m(\d+(?:\.\d+)?)s$/.exec(str);
	if (compound) {
		const mins = Number(compound[1]);
		const secs = Number(compound[2]);
		return Math.round((mins * 60 + secs) * 1000);
	}

	// Explicit unit suffix: ms, s, m
	const unitMatch = /^(-?\d+(?:\.\d+)?)(ms|s|m)$/.exec(str);
	if (unitMatch) {
		const num = Number(unitMatch[1]);
		const unit = unitMatch[2];
		if (!Number.isFinite(num) || num < 0) {
			throw new Error(`Invalid --${flagName} value (must be >= 0): ${raw}`);
		}
		if (unit === "ms") return Math.round(num);
		if (unit === "s") return Math.round(num * 1000);
		return Math.round(num * 60_000);
	}

	// Bare number
	if (/^-?\d+(?:\.\d+)?$/.test(str)) {
		const num = Number(str);
		if (!Number.isFinite(num) || num < 0) {
			throw new Error(`Invalid --${flagName} value (must be >= 0): ${raw}`);
		}
		if (defaultUnit === "ms") return Math.round(num);
		if (defaultUnit === "s") return Math.round(num * 1000);
		// auto: < 100 (or decimal) is seconds, >= 100 integer is milliseconds
		if (num > 0 && (num < 100 || str.includes("."))) {
			return Math.round(num * 1000);
		}
		return Math.round(num);
	}

	throw new Error(`Invalid --${flagName} value: "${raw}" (expected e.g. 1500ms, 1.5s, 01:02.5, or number)`);
}

function parseNumberFlag(raw, flagName) {
	if (raw === undefined || raw === null) return undefined;
	if (typeof raw === "boolean") throw new Error(`Missing numeric value for --${flagName}`);
	const n = Number(raw);
	if (!Number.isFinite(n)) throw new Error(`Invalid numeric value for --${flagName}: ${raw}`);
	return n;
}

export function parseBridgeResponse(text, status, ok) {
	let data = {};
	if (text && text.trim().length > 0) {
		try {
			data = JSON.parse(text);
		} catch {
			const snippet = text.trim().replace(/\s+/g, " ").slice(0, 240);
			if (!ok) {
				throw new Error(`[${status}] Bridge returned non-JSON error: ${snippet}`);
			}
			throw new Error(`[${status}] Bridge returned invalid JSON: ${snippet}`);
		}
	}
	if (!ok || data.ok === false) {
		const msg = data.reason || data.error || `HTTP ${status}`;
		throw new Error(data.hint ? `[${data.code || status}] ${msg}\nHint: ${data.hint}` : `[${data.code || status}] ${msg}`);
	}
	return data;
}

async function loadBridgeConfig() {
	const candidates = [
		process.env.PI_ANDROID_BRIDGE_FILE,
		process.env.PI_CODING_AGENT_DIR ? join(process.env.PI_CODING_AGENT_DIR, "device-bridge.json") : null,
		join(homedir(), ".pi", "agent", "device-bridge.json"),
		join(homedir(), ".pi", "device-bridge.json"),
		"/root/.pi/device-bridge.json",
		"/root/.pi/agent/device-bridge.json",
	].filter(Boolean);

	for (const p of candidates) {
		try {
			const parsed = JSON.parse(await readFile(p, "utf8"));
			if (typeof parsed.port === "number" && typeof parsed.token === "string") return parsed;
		} catch {
			// next candidate
		}
	}
	throw new Error("device-bridge.json not found. Ensure Pi Android bridge is running.");
}

async function call(endpoint, body = {}) {
	const cfg = await loadBridgeConfig();
	const payload = body && typeof body === "object" && !("cwd" in body) ? { ...body, cwd: process.cwd() } : body;
	const res = await fetch(`http://127.0.0.1:${cfg.port}${endpoint}`, {
		method: "POST",
		headers: {
			"Content-Type": "application/json",
			Authorization: `Bearer ${cfg.token}`,
		},
		body: JSON.stringify(payload),
	});
	const text = await res.text();
	return parseBridgeResponse(text, res.status, res.ok);
}

async function waitJob(jobId) {
	let lastPct = -1;
	let cancelling = false;
	const onSignal = (sig) => {
		if (cancelling) return;
		cancelling = true;
		process.stderr.write(`[pimedia] Received ${sig}, cancelling job ${jobId}...\n`);
		call("/app/jobs/cancel", { jobId })
			.catch(() => {})
			.finally(() => {
				process.exit(sig === "SIGINT" ? 130 : 143);
			});
	};
	process.on("SIGINT", onSignal);
	process.on("SIGTERM", onSignal);
	try {
		while (true) {
			const st = await call("/app/jobs/status", { jobId });
			if (st.progress !== lastPct) {
				lastPct = st.progress;
				process.stderr.write(`[pimedia] ${st.stage}: ${st.progress}%\n`);
			}
			if (st.status === "completed") return st.output || st;
			if (st.status === "failed") throw new Error(st.error || `Job ${jobId} failed`);
			if (st.status === "cancelled") throw new Error(`Job ${jobId} cancelled`);
			await new Promise((r) => setTimeout(r, 250));
		}
	} finally {
		process.off("SIGINT", onSignal);
		process.off("SIGTERM", onSignal);
	}
}

async function findSkillAsset(relPath) {
	const cfg = await loadBridgeConfig().catch(() => null);
	const skillDirs = [];
	if (process.env.PIMEDIA_SKILLS_DIR) {
		skillDirs.push(process.env.PIMEDIA_SKILLS_DIR);
	}
	if (typeof cfg?.skillsDir === "string" && cfg.skillsDir.length > 0) {
		skillDirs.push(cfg.skillsDir);
	}
	if (Array.isArray(cfg?.skillPaths)) {
		for (const p of cfg.skillPaths) {
			if (typeof p !== "string") continue;
			skillDirs.push(p.endsWith("/SKILL.md") ? dirname(dirname(p)) : p);
		}
	}
	// Co-located immutable media store: /opt/pi/media/pimedia.mjs -> /opt/pi/media/skills
	const scriptDir = dirname(fileURLToPath(import.meta.url));
	skillDirs.push(join(scriptDir, "skills"));
	skillDirs.push("/opt/pi/media/skills");
	const candidates = skillDirs.map((d) => join(d, relPath));
	for (const p of candidates) {
		if (existsSync(p)) return p;
	}
	return null;
}

async function loadCatalogItems() {
	const regPath = await findSkillAsset(join("hyperframes", "registry.json"));
	const catPath = await findSkillAsset(join("hyperframes", "catalog-index.json"));
	const reg = regPath ? JSON.parse(await readFile(regPath, "utf8")) : { items: [] };
	const cat = catPath ? JSON.parse(await readFile(catPath, "utf8")) : [];
	const catMap = new Map();
	if (Array.isArray(cat)) {
		for (const entry of cat) {
			if (entry && entry.name) catMap.set(entry.name, entry);
		}
	}
	const merged = [];
	const seen = new Set();
	for (const it of Array.isArray(reg.items) ? reg.items : []) {
		if (!it?.name) continue;
		seen.add(it.name);
		const rich = catMap.get(it.name);
		merged.push({
			name: it.name,
			type: rich?.type || String(it.type || "component").replace(/^hyperframes:/, ""),
			rawType: it.type || "hyperframes:component",
			title: rich?.title || it.name,
			description: rich?.description || "",
			tags: Array.isArray(rich?.tags) ? rich.tags : [],
		});
	}
	for (const entry of Array.isArray(cat) ? cat : []) {
		if (!entry?.name || seen.has(entry.name)) continue;
		merged.push({
			name: entry.name,
			type: entry.type || "component",
			rawType: `hyperframes:${entry.type || "component"}`,
			title: entry.title || entry.name,
			description: entry.description || "",
			tags: Array.isArray(entry.tags) ? entry.tags : [],
		});
	}
	if (merged.length === 0) {
		throw new Error("Bundled hyperframes catalog/registry index not found.");
	}
	return merged;
}

async function loadOfflineRegistryBundle() {
	const p = await findSkillAsset(join("hyperframes", "registry-bundle.json.br"));
	if (!p) return null;
	const compressed = await readFile(p);
	const raw = brotliDecompressSync(compressed).toString("utf8");
	return JSON.parse(raw);
}

function registryFolderForType(type) {
	if (String(type).includes("example")) return "examples";
	if (String(type).includes("block")) return "blocks";
	return "components";
}

function scoreCatalogHit(item, tokens) {
	if (tokens.length === 0) return 1;
	const nameL = item.name.toLowerCase();
	const titleL = (item.title || "").toLowerCase();
	const tagsL = (item.tags || []).join(" ").toLowerCase();
	const descL = (item.description || "").toLowerCase();
	let score = 0;
	for (const tk of tokens) {
		let matched = false;
		if (nameL === tk) {
			score += 20;
			matched = true;
		} else if (nameL.includes(tk)) {
			score += 10;
			matched = true;
		}
		if (tagsL.includes(tk)) {
			score += 8;
			matched = true;
		}
		if (titleL.includes(tk)) {
			score += 6;
			matched = true;
		}
		if (descL.includes(tk)) {
			score += 3;
			matched = true;
		}
		if (!matched) return 0;
	}
	return score;
}

export function resolveMaybeLocal(raw) {
	if (!raw) return raw;
	let s = String(raw).trim();
	if (s.startsWith("@")) s = s.slice(1).trim();
	if (/^(content|https?|file):\/\//i.test(s)) return s;
	if (s === "~") return homedir();
	if (s.startsWith("~/")) return resolve(join(homedir(), s.slice(2)));
	return resolve(s);
}

function requireSource(pos, usage) {
	if (!pos[0]) throw new Error(`Missing required source argument.\nUsage: ${usage}`);
	return resolveMaybeLocal(pos[0]);
}

let _cachedUpstreamLintMod = null;

/**
 * Loads the bundled official `@hyperframes/lint` runtime (`runtime/hf-lint.mjs.br`)
 * completely offline by lazily decompressing it once into a content-hashed temp module.
 */
export async function runUpstreamLint(html, options = {}) {
	if (!_cachedUpstreamLintMod) {
		const scriptDir = dirname(fileURLToPath(import.meta.url));
		const brPath = join(scriptDir, "runtime", "hf-lint.mjs.br");
		if (!existsSync(brPath)) {
			return null;
		}
		const compressed = await readFile(brPath);
		const hash = createHash("sha256").update(compressed).digest("hex").slice(0, 16);
		const cachePath = join(tmpdir(), `pimedia-hf-lint-${hash}.mjs`);
		if (!existsSync(cachePath)) {
			const decompressed = brotliDecompressSync(compressed);
			await writeFile(cachePath, decompressed);
		}
		_cachedUpstreamLintMod = await import(pathToFileURL(cachePath).href);
	}
	const { lintHyperframeHtml, shouldBlockRender } = _cachedUpstreamLintMod;
	const res = await lintHyperframeHtml(String(html || ""), {
		filePath: options.filePath || "index.html",
	});
	return {
		source: "bundled-upstream-hyperframes-lint",
		ok: Boolean(res?.ok),
		shouldBlockRender: typeof shouldBlockRender === "function" ? Boolean(shouldBlockRender(res)) : !res?.ok,
		errorCount: Number(res?.errorCount || 0),
		warningCount: Number(res?.warningCount || 0),
		infoCount: Number(res?.infoCount || 0),
		findings: Array.isArray(res?.findings) ? res.findings : [],
		timings: res?.timings || undefined,
	};
}

export function parseHtmlTimeline(html) {
	const rootMatch = html.match(/<[^>]*data-composition-id=["']([^"']+)["'][^>]*>/i);
	const attr = (tag, name) => {
		const m = tag.match(new RegExp(`${name}=["']([^"']+)["']`, "i"));
		return m ? m[1] : null;
	};
	const parseSec = (raw, fallback = 0) => {
		if (raw === null || raw === undefined || raw === "") return fallback;
		const s = String(raw).trim().toLowerCase();
		if (s.endsWith("ms")) {
			const v = Number(s.slice(0, -2));
			return Number.isFinite(v) ? v / 1000 : fallback;
		}
		if (s.endsWith("s")) {
			const v = Number(s.slice(0, -1));
			return Number.isFinite(v) ? v : fallback;
		}
		const v = Number(s);
		return Number.isFinite(v) ? v : fallback;
	};
	const rootTag = rootMatch ? rootMatch[0] : "";
	const rawClips = [];
	const clipRe = /<([a-zA-Z0-9-]+)\b([^>]*\b(?:data-start|data-scene-id|data-clip-id|data-composition-src|class=["'][^"']*\bclip\b)[^>]*)>/gi;
	let cm;
	while ((cm = clipRe.exec(html)) !== null) {
		const full = cm[0];
		if (full === rootTag) continue;
		const compSrc = attr(full, "data-composition-src");
		const startRaw = attr(full, "data-start") !== null ? attr(full, "data-start") : "0";
		const durRaw = attr(full, "data-duration");
		const id = attr(full, "id") || attr(full, "data-composition-id") || attr(full, "data-scene-id") || attr(full, "data-clip-id");
		rawClips.push({
			tag: cm[1].toLowerCase(),
			id,
			src: attr(full, "src") || compSrc,
			compositionSrc: compSrc || undefined,
			start: startRaw,
			duration: durRaw,
			durSec: durRaw !== null ? parseSec(durRaw, null) : null,
		});
	}
	// Resolve relative data-start expressions (`"intro"`, `"intro + 0.5"`, `"intro - 0.3"`)
	const byId = new Map();
	for (const c of rawClips) {
		if (c.id) byId.set(c.id, c);
	}
	const resolvedStart = new Map();
	const visiting = new Set();
	const resolveStart = (clip) => {
		if (resolvedStart.has(clip)) return resolvedStart.get(clip);
		if (visiting.has(clip)) return 0;
		visiting.add(clip);
		const raw = String(clip.start || "0").trim();
		let val = parseSec(raw, null);
		if (val === null) {
			const offM = /^([A-Za-z0-9_.:-]+)\s*([+-])\s*(\d+(?:\.\d+)?)\s*(ms|s)?$/i.exec(raw);
			const refId = offM ? offM[1] : /^[A-Za-z0-9_.:-]+$/.test(raw) ? raw : null;
			const offset = offM ? (offM[2] === "-" ? -1 : 1) * (Number(offM[3]) / (offM[4]?.toLowerCase() === "ms" ? 1000 : 1)) : 0;
			const target = refId ? byId.get(refId) : null;
			if (target) {
				const ts = resolveStart(target);
				val = Math.max(0, ts + (target.durSec || 0) + offset);
			} else {
				val = 0;
			}
		}
		visiting.delete(clip);
		resolvedStart.set(clip, val);
		return val;
	};
	const clips = rawClips.map((c) => {
		const absStart = Number(resolveStart(c).toFixed(3));
		return {
			tag: c.tag,
			id: c.id,
			src: c.src,
			...(c.compositionSrc ? { compositionSrc: c.compositionSrc } : {}),
			start: c.start,
			duration: c.duration,
			absStart,
			absEnd: c.durSec !== null ? Number((absStart + c.durSec).toFixed(3)) : null,
		};
	});
	return {
		compositionId: attr(rootTag, "data-composition-id") || "root",
		width: Number(attr(rootTag, "data-width") || 1080),
		height: Number(attr(rootTag, "data-height") || 1920),
		fps: Number(attr(rootTag, "data-fps") || 30),
		duration: attr(rootTag, "data-duration") || "3s",
		clips,
	};
}

export const DOC_TOPICS = {
	format: "hyperframes/references/format.md",
	compositions: "hyperframes/references/format.md",
	"data-attributes": "hyperframes/references/format.md",
	runtimes: "hyperframes/references/runtimes.md",
	gsap: "hyperframes/references/runtimes.md",
	motion: "hyperframes/references/motion.md",
	look: "hyperframes/references/look.md",
	film: "hyperframes/references/film.md",
	captions: "hyperframes/references/captions.md",
	overlays: "hyperframes/references/overlays.md",
	sound: "hyperframes/references/sound.md",
	story: "hyperframes/references/story.md",
	spec: "hyperframes/references/spec.md",
	storyboard: "hyperframes/references/storyboard.md",
	"storyboard-format": "hyperframes/references/storyboard-format.md",
	review: "hyperframes/references/review.md",
	troubleshooting: "hyperframes/references/review.md",
	"path-tracing": "hyperframes/references/path-tracing.md",
	themes: "hyperframes/themes/CONTRACT.md",
	sfx: "media-audio-sfx/audio/references/sfx.md",
	bgm: "media-audio-sfx/audio/references/bgm.md",
	audio: "media-audio-sfx/references/audio.md",
	mixing: "media-audio-sfx/references/mixing.md",
	grading: "media-audio-sfx/references/grading.md",
	"media-treatments": "media-audio-sfx/references/media-treatments.md",
	treatments: "media-audio-sfx/references/media-treatments.md",
	discovery: "hyperframes-registry/references/discovery.md",
	search: "hyperframes-registry/references/search.md",
	"wiring-blocks": "hyperframes-registry/references/wiring-blocks.md",
	"wiring-components": "hyperframes-registry/references/wiring-components.md",
	"reverse-start": "reverse-any-video/references/start.md",
	"reverse-match": "reverse-any-video/references/match.md",
};

export const DEFAULT_HYPERFRAMES_CONFIG = {
	$schema: "https://hyperframes.heygen.com/schema/hyperframes.json",
	registry: "https://raw.githubusercontent.com/heygen-com/hyperframes/main/registry",
	paths: {
		blocks: "compositions",
		components: "compositions/components",
		assets: "assets",
	},
	media: {
		autoProxy: true,
	},
};

export const PREVIEW_IGNORED_DIRS = new Set([
	".cache",
	".git",
	".hyperframes",
	".next",
	".thumbnails",
	".transcode-cache",
	".vite",
	".waveform-cache",
	".pi",
	"build",
	"coverage",
	"dist",
	"node_modules",
	"outputs",
	"renders",
]);

export function resolveInitDestDir(rawArg, cwd = process.cwd()) {
	if (!rawArg) return resolve(cwd);
	const trimmed = String(rawArg).trim();
	if (!trimmed) return resolve(cwd);
	// Bare project slug (e.g. `pimedia init launch-promo`) defaults to `<cwd>/videos/<slug>`
	// while explicit relative (`./foo`, `a/b`) or absolute paths stay untouched for compatibility.
	if (!trimmed.includes("/") && !trimmed.includes("\\") && trimmed !== "." && trimmed !== "..") {
		return resolve(join(cwd, "videos", trimmed));
	}
	return resolve(cwd, trimmed);
}

export function buildScaffoldHtml({ title = "Pi Studio Composition", width = 1080, height = 1920, fps = 30, duration = "5s", themeCss = null } = {}) {
	const safeTitle = String(title).replace(/[&<>"]/g, (ch) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[ch]);
	const numericDur = (() => {
		const m = String(duration).trim().match(/^([0-9.]+)\s*(ms|s)?$/i);
		if (!m) return "5";
		const v = Number(m[1]);
		if (!Number.isFinite(v) || v <= 0) return "5";
		return m[2]?.toLowerCase() === "ms" ? String(v / 1000) : String(v);
	})();
	const themeLink = themeCss ? `  <link rel="stylesheet" href="./${themeCss}" />\n` : "";
	return `<!doctype html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=${width}, height=${height}" />
  <title>${safeTitle}</title>
${themeLink}  <style>
    :root {
      --ground: #0b0d12;
      --ink: #f5f7fb;
      --accent: #7dd3fc;
      --font-display: system-ui, -apple-system, sans-serif;
    }
    * { box-sizing: border-box; margin: 0; padding: 0; }
    html, body {
      width: ${width}px;
      height: ${height}px;
      overflow: hidden;
      background: var(--ground);
      color: var(--ink);
      font-family: var(--font-display);
    }
    #root {
      position: relative;
      width: 100%;
      height: 100%;
      display: flex;
      align-items: center;
      justify-content: center;
      flex-direction: column;
      gap: 20px;
      padding: 64px;
      text-align: center;
    }
    #title {
      font-size: 76px;
      font-weight: 700;
      line-height: 1.08;
      letter-spacing: -0.03em;
    }
  </style>
</head>
<body>
  <div
    id="root"
    data-composition-id="main"
    data-start="0"
    data-duration="${numericDur}"
    data-width="${width}"
    data-height="${height}"
    data-fps="${fps}"
  >
    <h1 id="title" class="clip" data-start="0" data-duration="${numericDur}" data-track-index="0" data-var-text="title">${safeTitle}</h1>
  </div>
  <script>
    window.__timelines = window.__timelines || {};
    if (window.gsap) {
      const tl = window.gsap.timeline({ paused: true });
      tl.fromTo("#title", { opacity: 0, y: 24 }, { opacity: 1, y: 0, duration: 0.45, ease: "power3.out" }, 0);
      window.__timelines["main"] = tl;
      tl.seek(0);
    }
  </script>
</body>
</html>
`;
}

function findNearestHyperframesConfig(startDir) {
	let dir = resolve(startDir);
	for (let depth = 0; depth < 6; depth++) {
		const cfgPath = join(dir, "hyperframes.json");
		if (existsSync(cfgPath)) return { projectRoot: dir, configPath: cfgPath };
		const parent = dirname(dir);
		if (parent === dir) break;
		dir = parent;
	}
	return null;
}

async function readHyperframesConfig(projectDir) {
	const cfgPath = join(projectDir, "hyperframes.json");
	if (!existsSync(cfgPath)) return null;
	try {
		return JSON.parse(await readFile(cfgPath, "utf8"));
	} catch {
		return null;
	}
}

async function recordRegistryItemsInConfig(projectDir, newItems) {
	if (!projectDir || !newItems.length) return;
	const cfgPath = join(projectDir, "hyperframes.json");
	if (!existsSync(cfgPath)) return;
	try {
		const raw = await readFile(cfgPath, "utf8");
		const parsed = JSON.parse(raw.replace(/^\uFEFF/, ""));
		if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return;
		const existing = Array.isArray(parsed.registryItems) ? parsed.registryItems : [];
		const byName = new Map(existing.filter((x) => x && x.name).map((x) => [x.name, x]));
		for (const item of newItems) byName.set(item.name, item);
		parsed.registryItems = [...byName.values()];
		await writeFile(cfgPath, `${JSON.stringify(parsed, null, 2)}\n`, "utf8");
	} catch {
		// Best-effort provenance update; never fail `add`
	}
}

async function readHistoryHomeAsync(projectDir) {
	const idFile = join(projectDir, ".hyperframes", "history-id");
	const roots = [
		process.env.HYPERFRAMES_HISTORY_ROOT,
		process.env.HYPERFRAMES_CACHE_DIR ? join(resolve(process.env.HYPERFRAMES_CACHE_DIR), "history") : null,
		join(homedir(), ".cache", "hyperframes", "history"),
	].filter(Boolean);
	if (existsSync(idFile)) {
		try {
			const id = (await readFile(idFile, "utf8")).trim();
			if (/^[0-9a-f-]{36}$/i.test(id)) {
				for (const r of roots) {
					const candidate = join(r, id);
					if (existsSync(candidate)) return { historyId: id, homeDir: candidate };
				}
				return { historyId: id, homeDir: join(roots[0], id) };
			}
		} catch {
			// fall through
		}
	}
	return null;
}

async function readProjectHistoryEntries(projectDir) {
	const home = await readHistoryHomeAsync(projectDir);
	const logPath = home ? join(home.homeDir, "log.jsonl") : null;
	if (!logPath || !existsSync(logPath)) {
		return { historyId: home?.historyId || null, entries: [] };
	}
	const raw = await readFile(logPath, "utf8");
	const entries = [];
	for (const line of raw.split(/\r?\n/)) {
		const trimmed = line.trim();
		if (!trimmed) continue;
		try {
			const rec = JSON.parse(trimmed);
			if (rec?.type === "entry" && rec.entry) {
				entries.push(rec.entry);
			}
		} catch {
			// ignore torn trailing line
		}
	}
	return { historyId: home.historyId, entries };
}

async function readAppHistoryTurns(projectDir) {
	const file = join(projectDir, ".hyperframes", "app-history.jsonl");
	if (!existsSync(file)) return [];
	const raw = await readFile(file, "utf8");
	const turns = [];
	for (const line of raw.split(/\r?\n/)) {
		const trimmed = line.trim();
		if (!trimmed) continue;
		try {
			const rec = JSON.parse(trimmed);
			if (rec && typeof rec === "object") turns.push(rec);
		} catch {
			// ignore torn line
		}
	}
	return turns;
}

function compactObject(obj) {
	const out = {};
	for (const [k, v] of Object.entries(obj)) {
		if (v !== undefined) out[k] = v;
	}
	return out;
}

/**
 * Build the request body for `/app/studio/{check,still,preview,render,pdf}`.
 * - Directories set ONLY `projectDir`; HTML files set ONLY `htmlPath`.
 * - `.json` specs are loaded first, with relative `htmlPath`/`projectDir` resolved relative to the spec file,
 *   and explicit CLI flags always override values from the JSON spec.
 */
export async function buildStudioBody(target, flags, readFileFn = readFile) {
	if (!target) {
		throw new Error("Missing target HTML file, project directory, or timeline spec JSON.\nRun 'pimedia studio --help' for usage.");
	}
	const resolvedTarget = resolveMaybeLocal(target);
	const isJson = /\.json$/i.test(resolvedTarget);
	const isHtmlExt = /\.html?$/i.test(resolvedTarget);

	let baseSpec = {};
	if (isJson) {
		const rawSpec = await readFileFn(resolvedTarget, "utf8");
		let parsed;
		try {
			parsed = JSON.parse(rawSpec);
		} catch (e) {
			throw new Error(`Invalid JSON spec in ${resolvedTarget}: ${e.message}`);
		}
		if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
			throw new Error(`Timeline spec JSON must be a JSON object: ${resolvedTarget}`);
		}
		baseSpec = { ...parsed };
		const specDir = dirname(resolvedTarget);
		if (typeof baseSpec.htmlPath === "string" && baseSpec.htmlPath && !isAbsolute(baseSpec.htmlPath) && !/^(content|https?|file):\/\//i.test(baseSpec.htmlPath)) {
			baseSpec.htmlPath = resolve(specDir, baseSpec.htmlPath);
		}
		if (typeof baseSpec.projectDir === "string" && baseSpec.projectDir && !isAbsolute(baseSpec.projectDir)) {
			baseSpec.projectDir = resolve(specDir, baseSpec.projectDir);
		}
	} else {
		let isDir = false;
		if (existsSync(resolvedTarget)) {
			try {
				isDir = statSync(resolvedTarget).isDirectory();
			} catch {
				isDir = false;
			}
		} else {
			isDir = !isHtmlExt;
		}
		if (isDir) {
			baseSpec.projectDir = resolvedTarget;
		} else {
			baseSpec.htmlPath = resolvedTarget;
		}
	}

	const codecNorm = flags.codec ? String(flags.codec).toLowerCase() : undefined;
	const videoMime =
		codecNorm === "hevc" || codecNorm === "h265"
			? "video/hevc"
			: codecNorm === "avc" || codecNorm === "h264"
				? "video/avc"
				: codecNorm === "av1" || codecNorm === "av01"
					? "video/av01"
					: codecNorm === "vp9"
						? "video/x-vnd.on2.vp9"
						: codecNorm === "vp8"
							? "video/x-vnd.on2.vp8"
							: codecNorm
								? (() => {
										throw new Error(`Unsupported --codec "${flags.codec}". Use h264, h265, av1, vp8, or vp9.`);
									})()
								: undefined;

	let parsedVars;
	const rawVars = flags.vars ?? flags.variables;
	if (rawVars !== undefined) {
		try {
			const v = JSON.parse(String(rawVars));
			if (!v || typeof v !== "object" || Array.isArray(v)) {
				throw new Error("expected JSON object");
			}
			parsedVars = v;
		} catch (e) {
			throw new Error(`Invalid --vars JSON: ${e.message}`);
		}
	}

	const rawTargetSize = flags["target-size-mb"] ?? flags["target-size"] ?? flags.targetSizeMb;
	const rawAt = flags.at ?? flags.time ?? flags["time-ms"] ?? flags.timeMs;
	const rawOut = flags.out ?? flags.output;
	const singleTimeMs =
		rawAt !== undefined && !String(rawAt).includes(",")
			? parseDurationMs(rawAt, "auto", "at")
			: undefined;

	const cliOverrides = compactObject({
		width: parseNumberFlag(flags.width, "width"),
		height: parseNumberFlag(flags.height, "height"),
		fps: parseNumberFlag(flags.fps, "fps"),
		durationMs: parseDurationMs(flags.duration, "ms", "duration"),
		timeMs: singleTimeMs,
		outputPath: rawOut ? resolve(String(rawOut)) : undefined,
		videoMime,
		container: flags.container !== undefined ? String(flags.container) : undefined,
		bitrate: parseNumberFlag(flags.bitrate, "bitrate"),
		targetSizeMb: parseNumberFlag(rawTargetSize, "target-size-mb"),
		quality: flags.quality !== undefined ? String(flags.quality) : undefined,
		format: flags.format !== undefined ? String(flags.format) : undefined,
		variables: parsedVars,
		verifyFrames: parseNumberFlag(flags.verify, "verify"),
		saveToGallery: flags.save !== undefined ? Boolean(flags.save) : undefined,
		overwrite: flags["no-overwrite"] ? false : flags.overwrite !== undefined ? Boolean(flags.overwrite) : undefined,
		album: flags.album !== undefined ? String(flags.album) : undefined,
		hdrMode: flags["hdr-mode"] !== undefined ? String(flags["hdr-mode"]) : undefined,
		iFrameIntervalSec: parseNumberFlag(flags["iframe-interval"], "iframe-interval"),
		maxBFrames: parseNumberFlag(flags["max-bframes"], "max-bframes"),
		portraitEncoding: flags["portrait-encoding"] !== undefined ? Boolean(flags["portrait-encoding"]) : undefined,
		retainUltraHdr: flags["retain-ultra-hdr"] !== undefined ? Boolean(flags["retain-ultra-hdr"]) : undefined,
		resumeFromPath: flags["resume-from"] ? resolve(String(flags["resume-from"])) : undefined,
		enableUltraHdr: flags["ultra-hdr"] !== undefined ? Boolean(flags["ultra-hdr"]) : undefined,
		landscape: flags.landscape !== undefined ? Boolean(flags.landscape) : undefined,
		paperSize: flags.paper !== undefined ? String(flags.paper) : undefined,
		useCache: flags["no-cache"] ? false : undefined,
	});

	return { ...baseSpec, ...cliOverrides };
}

function getMemoryFilePath() {
	if (process.env.HYPERFRAMES_MEMORY_FILE) return resolve(process.env.HYPERFRAMES_MEMORY_FILE);
	return join(homedir(), ".hyperframes", "memory.json");
}

async function readMemoryEntries() {
	const file = getMemoryFilePath();
	if (!existsSync(file)) return [];
	try {
		const raw = JSON.parse(await readFile(file, "utf8"));
		const arr = Array.isArray(raw) ? raw : (raw && Array.isArray(raw.entries) ? raw.entries : []);
		return arr
			.map((item, idx) =>
				typeof item === "string"
					? { index: idx + 1, text: item, createdAt: null }
					: { index: idx + 1, text: String(item?.text ?? ""), createdAt: item?.createdAt ?? null },
			)
			.filter((x) => x.text.trim().length > 0);
	} catch {}
	return [];
}

async function writeMemoryEntries(entries) {
	const file = getMemoryFilePath();
	await mkdir(dirname(file), { recursive: true });
	const normalized = entries
		.map((e) => ({
			text: String(e.text ?? "").trim(),
			createdAt: e.createdAt || new Date().toISOString(),
		}))
		.filter((e) => e.text.length > 0);
	await writeFile(file, `${JSON.stringify({ entries: normalized }, null, 2)}
`, "utf8");
	return normalized.map((e, i) => ({ index: i + 1, ...e }));
}

export function computeRangeTimestampsMs(rangeStr, frameCount = 8) {
	const parts = String(rangeStr || "").split(",").map((s) => s.trim()).filter(Boolean);
	if (parts.length !== 2) {
		throw new Error(`Invalid --range value (expected START,END): ${rangeStr}`);
	}
	const startMs = parseDurationMs(parts[0], "auto", "range");
	const endMs = parseDurationMs(parts[1], "auto", "range");
	if (endMs < startMs) {
		throw new Error(`Invalid --range value (END < START): ${rangeStr}`);
	}
	const n = Math.max(2, Math.min(48, Math.round(Number(frameCount) || 8)));
	if (endMs === startMs) return [startMs];
	const out = [];
	for (let i = 0; i < n; i++) {
		out.push(Math.round(startMs + ((endMs - startMs) * i) / (n - 1)));
	}
	return [...new Set(out)];
}

export function computeReviewTimestampsMs(html, maxFrames = 10, options = {}) {
	const tl = parseHtmlTimeline(html || "");
	const parsedDur = (() => {
		if (Number.isFinite(Number(tl?.durationMs)) && Number(tl.durationMs) > 0) return Number(tl.durationMs);
		try {
			return parseDurationMs(tl?.duration, "s", "duration");
		} catch {
			return undefined;
		}
	})();
	const durMs = Math.max(1000, parsedDur || 5000);
	const noEnd = Boolean(options?.noEnd);
	const capFrames = Math.max(1, Math.min(48, Math.round(Number(maxFrames) || 10)));
	const maxEndMs = noEnd ? Math.max(0, durMs - 100) : durMs;

	if (options?.evenOnly) {
		if (capFrames === 1) return [Math.round(maxEndMs * 0.5)];
		const startMs = noEnd ? Math.round(durMs * 0.1) : 0;
		const endMs = noEnd ? Math.max(startMs, Math.round(durMs * 0.9)) : maxEndMs;
		const even = [];
		for (let i = 0; i < capFrames; i++) {
			even.push(Math.round(startMs + ((endMs - startMs) * i) / Math.max(1, capFrames - 1)));
		}
		return [...new Set(even)];
	}

	const rawPts = new Set([0]);
	const clips = Array.isArray(tl?.clips) ? tl.clips : [];
	for (const c of clips) {
		const s = Number.isFinite(Number(c.startMs))
			? Number(c.startMs)
			: Number.isFinite(Number(c.absStart))
				? Math.round(Number(c.absStart) * 1000)
				: NaN;
		const d = Number.isFinite(Number(c.durationMs))
			? Number(c.durationMs)
			: Number.isFinite(Number(c.absEnd)) && Number.isFinite(s)
				? Math.max(0, Math.round(Number(c.absEnd) * 1000) - s)
				: NaN;
		if (Number.isFinite(s) && s >= 0 && s <= maxEndMs) {
			rawPts.add(Math.min(maxEndMs, Math.round(s + Math.min(350, Number.isFinite(d) && d > 0 ? d * 0.25 : 250))));
			if (Number.isFinite(d) && d > 800) {
				rawPts.add(Math.min(maxEndMs, Math.round(s + d * 0.55)));
			}
		}
	}
	if (rawPts.size < Math.min(4, capFrames)) {
		const count = Math.max(Math.min(4, capFrames), Math.min(capFrames, Math.ceil(durMs / 2500) + 1));
		for (let i = 0; i < count; i++) {
			rawPts.add(Math.round((maxEndMs * i) / Math.max(1, count - 1)));
		}
	} else if (!noEnd) {
		rawPts.add(Math.max(0, durMs - 100));
	}
	const sorted = [...rawPts].filter((t) => t >= 0 && t <= maxEndMs).sort((a, b) => a - b);
	if (sorted.length <= capFrames) return sorted;
	const picked = [];
	for (let i = 0; i < capFrames; i++) {
		const idx = Math.round((i * (sorted.length - 1)) / Math.max(1, capFrames - 1));
		picked.push(sorted[idx]);
	}
	return [...new Set(picked)];
}

const HELP_MAP = {
	media: [
		"pimedia media <subcommand> [source] [flags]",
		"  browse [--type all|visual|image|video|audio] [--query q] [--album a] [--favorite] [--volume name] [--limit 16] [--cols 4] [--width 240] [--out file]",
		"  list|find [--type all|visual|image|video|audio] [--query q] [--album a] [--favorite] [--after sec] [--before sec] [--since-generation n] [--volume name] [--limit 40]",
		"  stats [--volume name]",
		"  albums [--type all|image|video|audio] [--volume name]",
		"  thumbnail <source...> [--width 320] [--out dir]",
		"  probe|inspect <source...>",
		"  analyze <source> [--include inspect,strip,scene_cuts,audio] [--buckets 12] [--width 240] [--out file]",
		"  frames <source> [--times 0,1000,2000] [--interval 1000] [--exact] [--width 720] [--out dir]",
		"  strip <source> [--buckets 12] [--beat-aligned] [--exact] [--cols 4] [--width 240] [--out file]",
		"  contact-sheet <source...> [--cols 4] [--rows 3] [--frames-per-source 6] [--width 320] [--out file]",
		"  scene-cuts <source> [--sheet] [--out file]",
		"  scan <source> [--step 100|0] [--max-samples 180]   (0 or everyFrame scans every frame)",
		"  analyze-audio <source...> [--no-beats] [--timeline] [--max-timeline-points 120] [--full] [--speech-mode auto|energy]",
		"  exif <source> [--strip] [--in-place] [--out file]   (omit --strip to read EXIF)",
		"  import <uri> [--out path]",
		"  save <file> [--name filename] [--album name] [--no-overwrite]",
	].join("\n"),
	render: [
		"pimedia render <project|html|spec.json> [flags]",
		"  pimedia render <project|html|spec.json> --out out.mp4 [--width W] [--height H] [--fps 30] [--duration 5s|5000ms] [--codec h264|h265] [--target-size-mb 2] [--vars '{...}'] [--verify 3] [--save] [--no-cache]",
		"  pimedia render still <project|html|spec.json> --at 1.5s[,3.0s] --out frame.png|outDir",
		"  pimedia render pdf <project|html> --out doc.pdf [--landscape] [--paper A4]",
		"  pimedia render check <project|html|spec.json>",
		"  pimedia render preview <project|html|spec.json> [--out out.mp4]",
		"  pimedia render cache-clear",
	].join("\n"),
	studio: [
		"pimedia studio <check|still|preview|render|pdf|cache-clear> <project|html|spec.json> [flags]",
		"  check       Validate HTML or timeline spec and inspect selected tier (tier0_passthrough / tier1_media3_hardware / tier2_hyperframes_oes)",
		"  still       Render one or multiple frames (--at <1.5s|0.5s,1.5s,3.0s> --out frame.png|dir)",
		"  preview     Fast 720p hardware MP4 preview",
		"  render      Full hardware render (--out out.mp4 --codec h264|h265 --target-size-mb 2 --verify 3 --save --no-cache)",
		"  pdf         Export HTML document to paginated PDF (--out doc.pdf --landscape --paper A4)",
		"  cache-clear Clear Studio segment cache",
	].join("\n"),
	init: "pimedia init [dir] [--width 1080] [--height 1920] [--fps 30] [--duration 5s] [--theme bold|editorial|neutral] [--title '...']",
	docs: "pimedia docs [list | format | runtimes | motion | look | film | captions | sound | storyboard | review | sfx | bgm | mixing | discovery | wiring-blocks | wiring-components]",
	check: "pimedia check <project|html|spec.json> [--width W] [--height H] [--fps 30] [--duration 5s] [--offline]",
	lint: "pimedia lint <projectDir|index.html>   Run official bundled @hyperframes/lint checks 100% offline",
	still: "pimedia still <project|html|spec.json> [--at 1.5s|0.5s,1.5s,3s] [--out frame.png|outDir] [--format png|jpg|webp] [--quality 92]",
	snapshot: "pimedia snapshot <project|html|spec.json> [--at 1.5s|0.5s,1.5s,3s] [--range 0s,5s --frames 8] [--review] [--out frame.png|outDir]",
	keyframes: "pimedia keyframes <project|html|spec.json> [--at ...] [--range 0s,5s --frames 8] [--review] [--out outDir]",
	memory: "pimedia memory [list | add \"<note>\" | remove <index> | clear] [--json]",
	doctor: "pimedia doctor [--json]   Check Node, bundled HyperFrames lint/registry/runtime assets, and local bridge",
	beats: "pimedia beats <audioOrVideoFile> [--json]   Analyze audio beat grid, BPM, energy, and loudness",
	audio: "pimedia audio <audioOrVideoFile> [--json]   Analyze audio track peaks, beats, speech, and loudness",
	measure: "pimedia measure cuts <video> [--sheet] [--out file]\npimedia measure frames <video> [--range 0s,5s --every 0.5s | --times 0,1000] [--width 720] [--out dir]",
	history: "pimedia history [projectDir] [--since mine|agent] [--since-agent] [--who person|agent|outside] [--limit 20]",
	"catch-up": "pimedia catch-up [projectDir]   Summarize recent user edits and app turns since the last agent edit",
	clean: "pimedia clean [projectDir] [--snapshots] [--dry-run]   Remove cache directories and optional snapshots",
	preview: "pimedia preview <project|html|spec.json> [--out preview.mp4] [--duration 5s]",
	pdf: "pimedia pdf <project|html> [--out doc.pdf] [--landscape] [--paper A4|Letter]",
	"cache-clear": "pimedia cache-clear   Clear Studio segment cache",
	timeline: "pimedia timeline <projectDir|index.html>   Inspect composition dimensions, fps, duration, and clips",
	info: "pimedia info <projectDir|index.html>   Alias for 'pimedia timeline'",
	registry: "pimedia catalog [--query q] [--tag t] [--type component|block|example] [--limit 30]\npimedia add <name> [destDir] [--vars '{...}'] [--remote]",
	catalog: "pimedia catalog [--query q] [--tag t] [--type component|block|example] [--limit 30]",
	add: "pimedia add <name> [destDir] [--vars '{...}'] [--remote]",
	sfx: "pimedia sfx [list | path <name> | <query>]",
	shaders: "pimedia shaders [list | path]   List the 13 bundled upstream WebGL shader transitions and offline runtime script path",
	theme: "pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
	themes: "pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
	health: "pimedia health   Check Pi Android device bridge health",
};

export async function main(rawArgs = process.argv.slice(2)) {
	let [group, sub, ...rest] = rawArgs;
	if (!group || group === "-h" || group === "--help") {
		console.log(
			[
				"pimedia — Pi Android Native Media, 3-Tier Media3/HyperFrames Studio & Offline Registry CLI",
				"  pimedia health",
				"  pimedia init [dir] [--width 1080] [--height 1920] [--fps 30] [--duration 5s] [--theme bold|editorial|neutral]",
				"  pimedia docs [list | <topic>]                                        (offline HyperFrames & Media craft docs)",
				"  pimedia catalog [--query <q>] [--tag <tag>] [--type component|block|example] [--limit 30] [--json]",
				"  pimedia add <name> [destDir] [--vars '{...}'] [--remote] [--json]   (461 items 100% offline!)",
				"  pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
				"  pimedia shaders [list | path]                                        (13 bundled WebGL GLSL transitions)",
				"  pimedia sfx [list | path <name> | <query>]                           (19 bundled offline MP3s)",
				"  pimedia lint <projectOrHtml>                                         (official @hyperframes/lint 100% offline)",
				"  pimedia check|still|preview|render|pdf|cache-clear <projectOrHtmlOrJson> [flags...]",
				"  pimedia media <browse|list|stats|albums|thumbnail|probe|analyze|frames|strip|contact-sheet|scene-cuts|scan|analyze-audio|exif|import|save> [args...]",
				"  pimedia timeline|info <projectOrHtml>",
				"  pimedia history|catch-up|clean [projectDir] [flags...]",
				"  pimedia memory [add \"<note>\" | remove <index>] [--json]              (cross-session preferences)",
				"  pimedia doctor [--json]                                              (environment & bundled assets check)",
				"  pimedia snapshot|keyframes <projectOrHtml> [--review | --range a,b]  (review & range stills)",
				"  pimedia beats|audio <file> [--json]                                  (local beat & loudness analysis)",
				"  pimedia measure <cuts|frames> <video> [flags...]                     (scene cuts & frame extraction)",
			].join("\n"),
		);
		return;
	}

	if (rawArgs.slice(1).some((a) => a === "--help" || a === "-h")) {
		console.log(HELP_MAP[group] || `Usage: pimedia ${group} [args...] (run 'pimedia --help' for all commands)`);
		return;
	}

	if (group === "health") {
		console.log(JSON.stringify(await call("/app/health"), null, 2));
		return;
	}

	// Top-level convenience aliases
	if (group === "catalog") {
		rest = rawArgs.slice(1);
		group = "registry";
		sub = "search";
	} else if (group === "add") {
		rest = rawArgs.slice(1);
		group = "registry";
		sub = "add";
	} else if (group === "info") {
		group = "timeline";
	} else if (["check", "still", "preview", "pdf", "cache-clear", "cache_clear"].includes(group)) {
		sub = group;
		rest = rawArgs.slice(1);
		group = "studio";
	} else if (group === "render" && !["check", "still", "preview", "video", "render", "pdf", "cache-clear", "cache_clear"].includes(sub)) {
		rest = rawArgs.slice(1);
		group = "studio";
		sub = "render";
	} else if (group === "snapshot" || group === "keyframes") {
		rest = rawArgs.slice(1);
		group = "studio";
		sub = "still";
	} else if (group === "init" || group === "docs" || group === "lint" || group === "history" || group === "catch-up" || group === "clean" || group === "doctor" || group === "beats" || group === "audio") {
		rest = rawArgs.slice(1);
		sub = undefined;
	} else if (group === "memory") {
		if (!sub || sub.startsWith("-")) {
			rest = rawArgs.slice(1);
			sub = "list";
		}
	}

	const { pos, flags } = parseFlags(rest);

	if (group === "init") {
		const destDir = resolveInitDestDir(pos[0], process.cwd());
		const width = flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 1080;
		const height = flags.height !== undefined ? parseNumberFlag(flags.height, "height") : 1920;
		const fps = flags.fps !== undefined ? parseNumberFlag(flags.fps, "fps") : 30;
		const duration = flags.duration !== undefined ? String(flags.duration) : "5s";
		const slug = basename(destDir) || "video";
		const title = flags.title !== undefined ? String(flags.title) : "Pi Studio Composition";
		await mkdir(destDir, { recursive: true });
		await mkdir(join(destDir, "compositions"), { recursive: true });
		await mkdir(join(destDir, "assets"), { recursive: true });
		let themeCss = null;
		const filesWritten = [];
		if (flags.theme) {
			const cleanTheme = String(flags.theme).replace(/\.css$/, "");
			const themesDir = await findSkillAsset(join("hyperframes", "themes"));
			const srcTheme = themesDir ? join(themesDir, `${cleanTheme}.css`) : null;
			if (!srcTheme || !existsSync(srcTheme)) {
				throw new Error(`Theme not found: ${cleanTheme}. Available: bold, editorial, neutral`);
			}
			themeCss = `${cleanTheme}.css`;
			const themeOut = join(destDir, themeCss);
			await copyFile(srcTheme, themeOut);
			filesWritten.push(themeOut);
		}
		const indexPath = join(destDir, "index.html");
		const html = buildScaffoldHtml({ title, width, height, fps, duration, themeCss });
		await writeFile(indexPath, html, "utf8");
		filesWritten.unshift(indexPath);
		const configPath = join(destDir, "hyperframes.json");
		if (!existsSync(configPath)) {
			await writeFile(configPath, `${JSON.stringify(DEFAULT_HYPERFRAMES_CONFIG, null, 2)}\n`, "utf8");
			filesWritten.push(configPath);
		}
		const metaPath = join(destDir, "meta.json");
		if (!existsSync(metaPath)) {
			const meta = { id: slug, name: slug, createdAt: new Date().toISOString() };
			await writeFile(metaPath, `${JSON.stringify(meta, null, 2)}\n`, "utf8");
			filesWritten.push(metaPath);
		}
		console.log(JSON.stringify({ ok: true, projectDir: destDir, entryHtml: indexPath, configPath, metaPath, width, height, fps, duration, files: filesWritten }, null, 2));
		return;
	}
	if (group === "history") {
		const projectDir = resolveMaybeLocal(pos[0] || process.cwd());
		const limit = flags.limit !== undefined ? Math.max(1, parseNumberFlag(flags.limit, "limit")) : 20;
		const sinceVal = typeof flags.since === "string" ? flags.since.trim().toLowerCase() : "";
		const sinceAgent = Boolean(flags["since-agent"] || flags["since-ai"] || sinceVal === "mine" || sinceVal === "agent");
		const whoFilter = typeof flags.who === "string" ? flags.who.trim().toLowerCase() : "";
		const { historyId, entries } = await readProjectHistoryEntries(projectDir);
		let filtered = entries;
		if (sinceAgent) {
			let lastAgentIdx = -1;
			for (let i = entries.length - 1; i >= 0; i--) {
				if (entries[i]?.who?.kind === "agent") {
					lastAgentIdx = i;
					break;
				}
			}
			filtered = lastAgentIdx >= 0 ? entries.slice(lastAgentIdx + 1) : entries;
		}
		if (whoFilter) {
			filtered = filtered.filter((e) => String(e?.who?.kind || "").toLowerCase() === whoFilter);
		}
		const sliced = filtered.slice(-limit);
		console.log(JSON.stringify({ ok: true, projectDir, historyId, total: entries.length, count: sliced.length, entries: sliced }, null, 2));
		return;
	}
	if (group === "memory") {
		const file = getMemoryFilePath();
		if (sub === "add") {
			const text = pos.join(" ").trim();
			if (!text) throw new Error('Usage: pimedia memory add "<note>"');
			const existing = await readMemoryEntries();
			const updated = await writeMemoryEntries([...existing, { text, createdAt: new Date().toISOString() }]);
			console.log(JSON.stringify({ ok: true, file, count: updated.length, entries: updated }, null, 2));
			return;
		}
		if (sub === "remove" || sub === "rm" || sub === "delete") {
			const idx = parseNumberFlag(pos[0], "index");
			const existing = await readMemoryEntries();
			if (!Number.isInteger(idx) || idx < 1 || idx > existing.length) {
				throw new Error(`Invalid memory index ${pos[0]} (valid: 1..${existing.length})`);
			}
			const kept = existing.filter((_, i) => i !== idx - 1);
			const updated = await writeMemoryEntries(kept);
			console.log(JSON.stringify({ ok: true, file, count: updated.length, entries: updated }, null, 2));
			return;
		}
		if (sub === "clear") {
			await writeMemoryEntries([]);
			console.log(JSON.stringify({ ok: true, file, count: 0, entries: [] }, null, 2));
			return;
		}
		const entries = await readMemoryEntries();
		console.log(JSON.stringify({ ok: true, file, count: entries.length, entries }, null, 2));
		return;
	}
	if (group === "doctor") {
		const checks = {};
		checks.node = { ok: true, version: process.version };
		const runtimeDir = join(dirname(fileURLToPath(import.meta.url)), "runtime");
		const lintPath = join(runtimeDir, "hf-lint.mjs.br");
		checks.lint = { ok: existsSync(lintPath), path: existsSync(lintPath) ? lintPath : null };
		const bundlePath = await findSkillAsset(join("hyperframes", "registry-bundle.json.br"));
		const catalogPath = await findSkillAsset(join("hyperframes", "catalog-index.json"));
		checks.registry = { ok: Boolean(bundlePath && catalogPath), bundlePath: bundlePath || null, catalogPath: catalogPath || null };
		const themesDir = await findSkillAsset(join("hyperframes", "themes"));
		checks.themes = { ok: Boolean(themesDir && existsSync(themesDir)), path: themesDir || null };
		const shadersPath = join(runtimeDir, "shader-transitions.js");
		checks.shaders = { ok: Boolean(shadersPath && existsSync(shadersPath)), path: shadersPath || null };
		const sfxDir = await findSkillAsset(join("media-audio-sfx", "assets", "sfx"));
		let sfxCount = 0;
		if (sfxDir && existsSync(sfxDir)) {
			try { sfxCount = (await readdir(sfxDir)).filter((f) => f.endsWith(".mp3")).length; } catch {}
		}
		checks.sfx = { ok: sfxCount > 0, count: sfxCount, path: sfxDir || null };
		let bridge = { reachable: false };
		try {
			const health = await call("/app/health");
			bridge = { reachable: true, ok: Boolean(health?.ok ?? true) };
		} catch (err) {
			bridge = { reachable: false, error: err?.message || String(err) };
		}
		checks.bridge = bridge;
		const ok = Boolean(checks.node.ok && checks.lint.ok && checks.registry.ok && checks.themes.ok && checks.shaders.ok);
		console.log(JSON.stringify({ ok, platform: "pi-android", checks }, null, 2));
		return;
	}
	if (group === "beats" || group === "audio") {
		if (!pos[0]) throw new Error(`Usage: pimedia ${group} <audioOrVideoFile> [--json]`);
		const source = resolveMaybeLocal(pos[0]);
		const body = { source };
		if (flags["no-beats"]) body.includeBeats = false;
		if (flags.timeline) body.includeTimeline = true;
		if (flags.full) body.full = true;
		if (flags["speech-mode"]) body.speechMode = String(flags["speech-mode"]);
		console.log(JSON.stringify(await call("/app/media/analyze_audio", body), null, 2));
		return;
	}
	if (group === "measure") {
		if (sub === "cuts" || sub === "scene-cuts" || sub === "scene_cuts") {
			if (!pos[0]) throw new Error("Usage: pimedia measure cuts <video> [--sheet] [--out file]");
			const body = { source: resolveMaybeLocal(pos[0]) };
			if (flags.sheet) body.contactSheet = true;
			if (flags.out) body.outputPath = resolve(String(flags.out));
			if (flags.threshold !== undefined) body.threshold = parseNumberFlag(flags.threshold, "threshold");
			console.log(JSON.stringify(await call("/app/media/scene_cuts", body), null, 2));
			return;
		}
		if (sub === "frames") {
			if (!pos[0]) throw new Error("Usage: pimedia measure frames <video> [--range 0s,5s --every 0.5s | --times 0,1000] [--width 720] [--out dir]");
			const body = { source: resolveMaybeLocal(pos[0]) };
			if (flags.times) {
				body.timesMs = String(flags.times).split(",").map((s) => parseDurationMs(s.trim(), "ms", "times"));
			} else if (flags.range) {
				const parts = String(flags.range).split(",").map((s) => s.trim()).filter(Boolean);
				if (parts.length !== 2) throw new Error(`Invalid --range value (expected START,END): ${flags.range}`);
				const startMs = parseDurationMs(parts[0], "auto", "range");
				const endMs = parseDurationMs(parts[1], "auto", "range");
				if (flags.every) {
					const stepMs = Math.max(50, parseDurationMs(flags.every, "auto", "every"));
					const timesMs = [];
					for (let t = startMs; t <= endMs && timesMs.length < 60; t += stepMs) timesMs.push(Math.round(t));
					if (timesMs.length === 0 || timesMs[timesMs.length - 1] < endMs) timesMs.push(Math.round(endMs));
					body.timesMs = timesMs;
				} else {
					body.timesMs = computeRangeTimestampsMs(flags.range, flags.frames ?? 8);
				}
			} else if (flags.every || flags.interval) {
				body.intervalMs = parseDurationMs(flags.every ?? flags.interval, "auto", "every");
			}
			if (flags.width !== undefined) body.width = parseNumberFlag(flags.width, "width");
			if (flags.exact) body.exact = true;
			if (flags.out) body.outputDir = resolve(String(flags.out));
			console.log(JSON.stringify(await call("/app/media/frames", body), null, 2));
			return;
		}
		throw new Error(`Unknown measure subcommand: ${sub || "(missing)"}. Use 'cuts' or 'frames'.`);
	}
	if (group === "catch-up") {
		const projectDir = resolveMaybeLocal(pos[0] || process.cwd());
		const turns = await readAppHistoryTurns(projectDir);
		const { historyId, entries } = await readProjectHistoryEntries(projectDir);
		let lastAgentIdx = -1;
		for (let i = entries.length - 1; i >= 0; i--) {
			if (entries[i]?.who?.kind === "agent") {
				lastAgentIdx = i;
				break;
			}
		}
		const personEdits = (lastAgentIdx >= 0 ? entries.slice(lastAgentIdx + 1) : entries)
			.filter((e) => e?.who?.kind === "person" || e?.who?.kind === "outside");
		const changedFiles = [...new Set(personEdits.flatMap((e) => (e.files || []).map((f) => f.path)))].sort();
		const recentTurns = turns.slice(-10);
		console.log(JSON.stringify({
			ok: true,
			projectDir,
			historyId,
			turns: recentTurns,
			personEdits: personEdits.map((e) => ({
				id: e.id,
				label: e.label,
				who: e.who,
				endedAt: e.endedAt,
				files: (e.files || []).map((f) => f.path),
				targets: e.targets || [],
			})),
			files: changedFiles,
		}, null, 2));
		return;
	}
	if (group === "clean") {
		const projectDir = resolveMaybeLocal(pos[0] || process.cwd());
		const dryRun = Boolean(flags["dry-run"]);
		const includeSnapshots = Boolean(flags.snapshots);
		const targets = [
			{ what: "Video proxies", path: join(projectDir, ".transcode-cache") },
			{ what: "Thumbnails cache", path: join(projectDir, ".thumbnails") },
			{ what: "Waveform cache", path: join(projectDir, ".waveform-cache") },
		];
		if (includeSnapshots) {
			targets.push(
				{ what: "Snapshots", path: join(projectDir, ".hyperframes", "artifacts", "snapshots") },
				{ what: "Check reports", path: join(projectDir, ".hyperframes", "artifacts", "checks") },
			);
		}
		const removed = [];
		for (const t of targets) {
			if (!existsSync(t.path)) continue;
			if (!dryRun) await rm(t.path, { recursive: true, force: true });
			removed.push({ what: t.what, path: t.path });
		}
		console.log(JSON.stringify({ ok: true, dryRun, projectDir, removed }, null, 2));
		return;
	}

	if (group === "docs") {
		const topic = String(pos[0] || "list").trim().toLowerCase();
		if (topic === "list" || topic === "topics") {
			console.log(JSON.stringify({ topics: Object.keys(DOC_TOPICS).sort() }, null, 2));
			return;
		}
		const relPath = DOC_TOPICS[topic] || (topic.endsWith(".md") ? topic : null);
		if (!relPath) {
			throw new Error(`Unknown docs topic: "${topic}". Available: ${Object.keys(DOC_TOPICS).sort().join(", ")}`);
		}
		const found = await findSkillAsset(relPath);
		if (!found) {
			throw new Error(`Bundled doc not found for topic "${topic}" (${relPath}).`);
		}
		process.stdout.write(await readFile(found, "utf8"));
		return;
	}

	if (group === "themes" || group === "theme") {
		const themesDir = await findSkillAsset(join("hyperframes", "themes"));
		if (!themesDir) throw new Error("Bundled hyperframes themes directory not found.");
		const files = (await readdir(themesDir)).filter((f) => f.endsWith(".css")).sort();
		const targetName = group === "theme" ? (sub && !isOptionToken(sub) ? sub : pos[0]) : null;
		if (!targetName || targetName === "list") {
			console.log(
				JSON.stringify(
					{
						themesDir,
						themes: files.map((f) => ({ name: f.replace(/\.css$/, ""), path: join(themesDir, f) })),
					},
					null,
					2,
				),
			);
			return;
		}
		const cleanName = targetName.replace(/\.css$/, "");
		const srcFile = join(themesDir, `${cleanName}.css`);
		if (!existsSync(srcFile)) throw new Error(`Theme not found: ${cleanName}. Available: ${files.map((f) => f.replace(/\.css$/, "")).join(", ")}`);
		const destDir = resolve(pos[group === "theme" && sub && !isOptionToken(sub) ? 0 : 1] || process.cwd());
		await mkdir(destDir, { recursive: true });
		const outPath = join(destDir, `${cleanName}.css`);
		await copyFile(srcFile, outPath);
		console.log(JSON.stringify({ ok: true, theme: cleanName, path: outPath }, null, 2));
		return;
	}

	if (group === "sfx") {
		const manifestPath = await findSkillAsset(join("media-audio-sfx", "assets", "sfx", "manifest.json"));
		if (!manifestPath) throw new Error("Bundled SFX manifest.json not found.");
		const sfxDir = dirname(manifestPath);
		const manifest = JSON.parse(await readFile(manifestPath, "utf8"));
		const items = Array.isArray(manifest.items)
			? manifest.items
			: Object.entries(manifest).map(([k, v]) => ({ name: k, ...(typeof v === "object" ? v : { description: v }) }));
		if (sub === "path") {
			const name = String(pos[0] || "").replace(/\.mp3$/i, "");
			if (!name) throw new Error("Usage: pimedia sfx path <name>");
			const full = join(sfxDir, `${name}.mp3`);
			if (!existsSync(full)) throw new Error(`SFX not found: ${name}`);
			console.log(full);
			return;
		}
		const q = String(flags.query || pos[0] || (sub && sub !== "list" && !isOptionToken(sub) ? sub : "") || "").toLowerCase();
		const hits = q ? items.filter((it) => JSON.stringify(it).toLowerCase().includes(q)) : items;
		console.log(JSON.stringify({ sfxDir, count: hits.length, items: hits }, null, 2));
		return;
	}

	if (group === "shaders") {
		const scriptDir = dirname(fileURLToPath(import.meta.url));
		const runtimePath = join(scriptDir, "runtime", "shader-transitions.js");
		if (!existsSync(runtimePath)) throw new Error("Bundled shader-transitions.js runtime not found.");
		if (sub === "path") {
			console.log(runtimePath);
			return;
		}
		const lockPath = join(scriptDir, "upstream-lock.json");
		let shaders = [];
		let upstreamTag = null;
		if (existsSync(lockPath)) {
			try {
				const lock = JSON.parse(await readFile(lockPath, "utf8"));
				shaders = lock?.runtime?.shaderTransitions?.shaderNames || [];
				upstreamTag = lock?.releaseTag || null;
			} catch {
				shaders = [];
			}
		}
		console.log(
			JSON.stringify(
				{
					source: "bundled-offline",
					upstreamRelease: upstreamTag,
					webViewUrl: "/pi-runtime/shader-transitions.js",
					hostPath: runtimePath,
					globalName: "HyperFramesShaderTransitions",
					count: shaders.length,
					shaders,
				},
				null,
				2,
			),
		);
		return;
	}

	if (group === "timeline") {
		const rawTarget = sub && !isOptionToken(sub) ? sub : pos[0] || "index.html";
		const target = resolve(rawTarget);
		const htmlPath = existsSync(target) && statSync(target).isDirectory() ? join(target, "index.html") : /\.html?$/i.test(target) ? target : join(target, "index.html");
		const html = await readFile(htmlPath, "utf8");
		console.log(JSON.stringify(parseHtmlTimeline(html), null, 2));
		return;
	}

	if (group === "registry") {
		const items = await loadCatalogItems();
		if (sub === "search" || sub === "list") {
			const q = String(flags.query || pos[0] || "").toLowerCase().trim();
			const typeFilter = flags.type ? String(flags.type).toLowerCase() : "";
			const tagFilter = flags.tag ? String(flags.tag).toLowerCase() : "";
			const limit = flags.limit !== undefined ? parseNumberFlag(flags.limit, "limit") : 30;
			const tokens = q.split(/\s+/).filter(Boolean);
			const ranked = [];
			for (const it of items) {
				if (typeFilter && !it.type.toLowerCase().includes(typeFilter) && !it.rawType.toLowerCase().includes(typeFilter)) continue;
				if (tagFilter && !(it.tags || []).some((t) => String(t).toLowerCase().includes(tagFilter)) && !it.name.toLowerCase().includes(tagFilter)) continue;
				const score = scoreCatalogHit(it, tokens);
				if (score > 0) ranked.push({ score, item: it });
			}
			ranked.sort((a, b) => b.score - a.score || a.item.name.localeCompare(b.item.name));
			const hits = ranked.slice(0, limit).map((r) => ({
				name: r.item.name,
				type: r.item.type,
				title: r.item.title,
				description: r.item.description,
				tags: r.item.tags,
			}));
			console.log(JSON.stringify({ source: "bundled-offline", total: items.length, count: hits.length, items: hits }, null, 2));
			return;
		}
		if (sub === "add") {
			if (pos.length === 0) {
				throw new Error("Usage: pimedia add <name...> [destDir | --dir <dir>] [--flat] [--overwrite] [--vars '{...}'] [--remote]");
			}
			const itemMap = new Map(items.map((it) => [it.name, it]));
			const explicitDirFlag = flags.dir || flags.out || flags.dest || null;
			let names = [];
			let rawDestDir = explicitDirFlag ? String(explicitDirFlag) : null;
			if (!rawDestDir && pos.length >= 2 && !itemMap.has(pos[pos.length - 1])) {
				rawDestDir = pos[pos.length - 1];
				names = pos.slice(0, -1);
			} else {
				names = [...pos];
			}
			if (names.length === 0) {
				throw new Error("Usage: pimedia add <name...> [destDir | --dir <dir>] [--flat] [--overwrite] [--vars '{...}'] [--remote]");
			}
			const allowOverwrite = Boolean(flags.overwrite || flags.force);
			const flatMode = Boolean(flags.flat) && names.length === 1;
			const varsObj = flags.vars ? JSON.parse(String(flags.vars)) : null;
			const bundle = !flags.remote ? await loadOfflineRegistryBundle() : null;

			const installOne = async (name) => {
				const entry = itemMap.get(name);
				if (!entry) throw new Error(`Registry item not found: ${name}`);
				const folder = registryFolderForType(entry.rawType);
				const nearestCfg = findNearestHyperframesConfig(rawDestDir || process.cwd());
				const hfConfig = nearestCfg ? await readHyperframesConfig(nearestCfg.projectRoot) : null;
				const blocksDir = hfConfig?.paths?.blocks || "compositions";
				const componentsDir = hfConfig?.paths?.components || join("compositions", "components");
				const defaultSubdir = entry.type === "component" ? join(componentsDir, name) : join(blocksDir, name);
				let destBase;
				if (!rawDestDir) {
					destBase = resolve(join(nearestCfg ? nearestCfg.projectRoot : process.cwd(), defaultSubdir));
				} else {
					const resolvedParent = resolve(rawDestDir);
					// Isolate each template into `<destDir>/<name>/` unless `--flat` is requested
					// or `destDir` already ends with `<name>` — prevents installing multiple templates
					// into a shared directory (like `_refs`) from silently overwriting each other!
					destBase = flatMode || basename(resolvedParent) === name
						? resolvedParent
						: join(resolvedParent, name);
				}

				const pendingFiles = [];
				let sourceUsed = "bundled-offline";
				if (!flags.remote) {
					const bundledItem = bundle?.[name];
					if (bundledItem && bundledItem.files && Object.keys(bundledItem.files).length > 0) {
						for (const [relFile, rawContent] of Object.entries(bundledItem.files)) {
							let content = String(rawContent);
							if (varsObj && typeof varsObj === "object") {
								for (const [k, v] of Object.entries(varsObj)) {
									content = content.replaceAll(`{{${k}}}`, String(v));
								}
							}
							pendingFiles.push({ outPath: join(destBase, relFile), content });
						}
					}
				}

				if (pendingFiles.length === 0) {
					sourceUsed = "github-remote";
					const apiUrl = `https://api.github.com/repos/heygen-com/hyperframes/contents/registry/${folder}/${name}`;
					const res = await fetch(apiUrl, { headers: { "User-Agent": "pi-android-pimedia" } });
					if (!res.ok) throw new Error(`GitHub API ${res.status} fetching ${apiUrl}`);
					const files = await res.json();
					for (const f of Array.isArray(files) ? files : []) {
						if (f.type !== "file" || !f.download_url) continue;
						let content = await (await fetch(f.download_url, { headers: { "User-Agent": "pi-android-pimedia" } })).text();
						if (varsObj && typeof varsObj === "object") {
							for (const [k, v] of Object.entries(varsObj)) {
								content = content.replaceAll(`{{${k}}}`, String(v));
							}
						}
						pendingFiles.push({ outPath: join(destBase, f.name), content });
					}
				}

				if (!allowOverwrite) {
					const collisions = pendingFiles.filter((pf) => existsSync(pf.outPath)).map((pf) => pf.outPath);
					if (collisions.length > 0) {
						throw new Error(
							`Refusing to overwrite existing file(s) for "${name}" in ${destBase}: ${collisions.slice(0, 3).join(", ")}. Pass --overwrite to replace.`,
						);
					}
				}

				const written = [];
				for (const pf of pendingFiles) {
					await mkdir(dirname(pf.outPath), { recursive: true });
					await writeFile(pf.outPath, pf.content, "utf8");
					written.push(pf.outPath);
				}
				const entryHtml = written.find((p) => p.endsWith("/index.html")) || written.find((p) => /\.html?$/i.test(p)) || null;
				if (nearestCfg && entryHtml) {
					const relTarget = relative(nearestCfg.projectRoot, entryHtml).replace(/\\/g, "/");
					await recordRegistryItemsInConfig(nearestCfg.projectRoot, [{
						name,
						type: entry.rawType || (entry.type === "component" ? "hyperframes:component" : "hyperframes:block"),
						target: relTarget,
					}]);
				}
				return { ok: true, source: sourceUsed, name, type: entry.type, destDir: destBase, entryHtml, fileCount: written.length, files: written };
			};

			if (names.length === 1) {
				console.log(JSON.stringify(await installOne(names[0]), null, 2));
			} else {
				const results = [];
				for (const n of names) results.push(await installOne(n));
				console.log(JSON.stringify({ ok: true, count: results.length, items: results }, null, 2));
			}
			return;
		}
	}

	if (group === "media") {
		if (sub === "find" || sub === "list") {
			const out = await call(
				"/app/media/list",
				compactObject({
					type: flags.type || "all",
					query: flags.query,
					album: flags.album,
					limit: flags.limit !== undefined ? parseNumberFlag(flags.limit, "limit") : 40,
					offset: flags.offset !== undefined ? parseNumberFlag(flags.offset, "offset") : 0,
					sortBy: flags.sortBy || flags["sort-by"],
					sortOrder: flags.sortOrder || flags["sort-order"],
					minDurationMs: parseDurationMs(flags["min-duration"], "ms", "min-duration"),
					maxDurationMs: parseDurationMs(flags["max-duration"], "ms", "max-duration"),
					minWidth: parseNumberFlag(flags["min-width"], "min-width"),
					afterSec: parseNumberFlag(flags.after ?? flags.afterSec, "after"),
					beforeSec: parseNumberFlag(flags.before ?? flags.beforeSec, "before"),
					favoriteOnly: Boolean(flags.favorite || flags.favoriteOnly),
					sinceGeneration: parseNumberFlag(flags["since-generation"] ?? flags.sinceGeneration, "since-generation"),
					volume: flags.volume,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "browse") {
			const out = await call(
				"/app/media/browse",
				compactObject({
					type: flags.type || "all",
					query: flags.query,
					album: flags.album,
					limit: flags.limit !== undefined ? parseNumberFlag(flags.limit, "limit") : 16,
					offset: flags.offset !== undefined ? parseNumberFlag(flags.offset, "offset") : 0,
					sortBy: flags.sortBy || flags["sort-by"],
					sortOrder: flags.sortOrder || flags["sort-order"],
					minDurationMs: parseDurationMs(flags["min-duration"], "ms", "min-duration"),
					maxDurationMs: parseDurationMs(flags["max-duration"], "ms", "max-duration"),
					minWidth: parseNumberFlag(flags["min-width"], "min-width"),
					afterSec: parseNumberFlag(flags.after ?? flags.afterSec, "after"),
					beforeSec: parseNumberFlag(flags.before ?? flags.beforeSec, "before"),
					favoriteOnly: Boolean(flags.favorite || flags.favoriteOnly),
					sinceGeneration: parseNumberFlag(flags["since-generation"] ?? flags.sinceGeneration, "since-generation"),
					volume: flags.volume,
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : 0,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 240,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "stats") {
			console.log(JSON.stringify(await call("/app/media/stats", compactObject({ volume: flags.volume })), null, 2));
			return;
		}
		if (sub === "albums") {
			console.log(JSON.stringify(await call("/app/media/albums", compactObject({ type: flags.type || "all", volume: flags.volume })), null, 2));
			return;
		}
		if (sub === "thumbnail" || sub === "thumb" || sub === "thumbnails") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) throw new Error("Missing required source argument.\nUsage: pimedia media thumbnail <source...> [--width 320] [--out dir]");
			const out = await call(
				"/app/media/thumbnail",
				compactObject({
					...(sources.length > 1 ? { sources } : { source: sources[0] }),
					maxWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 320,
					format: flags.format || "jpg",
					quality: flags.quality !== undefined ? parseNumberFlag(flags.quality, "quality") : 85,
					outputDir: flags.out ? resolveMaybeLocal(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "probe" || sub === "inspect") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) throw new Error("Missing required source argument.\nUsage: pimedia media probe <source...>");
			const body = sources.length > 1 ? { sources } : { source: sources[0] };
			console.log(JSON.stringify(await call("/app/media/inspect", body), null, 2));
			return;
		}
		if (sub === "analyze") {
			const source = requireSource(pos, "pimedia media analyze <source> [--include inspect,strip,scene_cuts,audio] [--buckets 12] [--width 240] [--out file]");
			const include = flags.include
				? String(flags.include).split(",").map((s) => s.trim()).filter(Boolean)
				: undefined;
			const out = await call(
				"/app/media/analyze",
				compactObject({
					source,
					include,
					buckets: flags.buckets !== undefined ? parseNumberFlag(flags.buckets, "buckets") : 12,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 240,
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : 0,
					computeBeats: flags["no-beats"] ? false : true,
					speechDetectionMode: flags["speech-mode"] || flags.speechDetectionMode,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "frames" || sub === "image") {
			const source = requireSource(pos, "pimedia media frames <source> [--times 0,1000,2000] [--interval 1000] [--exact] [--width 720] [--out dir]");
			const timestampsMs = flags.times ? String(flags.times).split(",").map((t) => parseDurationMs(t, "ms", "times")).filter((n) => n !== undefined) : [];
			const out = await call(
				"/app/media/frames",
				compactObject({
					source,
					timestampsMs,
					intervalMs: flags.interval !== undefined ? parseDurationMs(flags.interval, "ms", "interval") : 0,
					exact: flags.exact !== undefined ? Boolean(flags.exact) : undefined,
					maxWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 720,
					outputDir: flags.out ? resolveMaybeLocal(String(flags.out)) : undefined,
					format: flags.format || "jpg",
					quality: flags.quality !== undefined ? parseNumberFlag(flags.quality, "quality") : 90,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "strip") {
			const source = requireSource(pos, "pimedia media strip <source> [--buckets 12] [--beat-aligned] [--exact] [--cols 4] [--width 240] [--out file]");
			const timestampsMs = flags.times ? String(flags.times).split(",").map((t) => parseDurationMs(t, "ms", "times")).filter((n) => n !== undefined) : [];
			const out = await call(
				"/app/media/strip",
				compactObject({
					source,
					buckets: flags.buckets !== undefined ? parseNumberFlag(flags.buckets, "buckets") : 12,
					timestampsMs,
					beatAligned: Boolean(flags["beat-aligned"] || flags.beatAligned),
					exact: flags.exact !== undefined ? Boolean(flags.exact) : undefined,
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : 0,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 240,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "contact_sheet" || sub === "contact-sheet") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) {
				throw new Error("Missing required source argument.\nUsage: pimedia media contact-sheet <source...> [--cols 4] [--rows 3] [--width 320] [--out file]");
			}
			const out = await call(
				"/app/media/contact_sheet",
				compactObject({
					...(sources.length > 1 ? { sources } : { source: sources[0] }),
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : undefined,
					rows: parseNumberFlag(flags.rows, "rows"),
					framesPerSource:
						flags["frames-per-source"] !== undefined || flags.framesPerSource !== undefined
							? parseNumberFlag(flags["frames-per-source"] ?? flags.framesPerSource, "frames-per-source")
							: undefined,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 320,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "scene_cuts" || sub === "scene-cuts") {
			const source = requireSource(pos, "pimedia media scene-cuts <source> [--sheet] [--out file]");
			const out = await call("/app/media/scene_cuts", {
				source,
				contactSheet: Boolean(flags.sheet),
				outputPath: flags.out ? resolve(String(flags.out)) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "scan") {
			const source = requireSource(pos, "pimedia media scan <source> [--step 100|0] [--max-samples 180]");
			const stepMs =
				flags.step === undefined
					? 100
					: typeof flags.step === "string" && flags.step.trim().toLowerCase() === "everyframe"
						? "everyFrame"
						: parseDurationMs(flags.step, "ms", "step");
			const out = await call("/app/media/scan", {
				source,
				stepMs,
				maxSamples: flags["max-samples"] !== undefined ? parseNumberFlag(flags["max-samples"], "max-samples") : 180,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "analyze_audio" || sub === "analyze-audio") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) {
				throw new Error("Missing required source argument.\nUsage: pimedia media analyze-audio <source...> [--no-beats] [--timeline] [--full]");
			}
			const summaryVal = flags.full ? false : flags.summary !== undefined ? Boolean(flags.summary) : undefined;
			const maxTimelinePoints = parseNumberFlag(flags["max-timeline-points"] ?? flags.maxTimelinePoints, "max-timeline-points");
			const out = await call(
				"/app/media/analyze_audio",
				compactObject({
					...(sources.length > 1 || flags.sources ? { sources } : { source: sources[0] }),
					computeBeats: flags["no-beats"] ? false : true,
					summary: summaryVal,
					timeline: flags.timeline !== undefined ? Boolean(flags.timeline) : undefined,
					maxTimelinePoints,
					speechDetectionMode: flags["speech-mode"] || flags.speechDetectionMode,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "exif") {
			const source = requireSource(pos, "pimedia media exif <source> [--strip] [--in-place] [--out file]");
			const out = await call("/app/media/exif", {
				source,
				stripAll: Boolean(flags.strip || flags.stripAll),
				inPlace: Boolean(flags["in-place"] || flags.inPlace),
				outputPath: flags.out ? resolve(String(flags.out)) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "import") {
			if (!pos[0]) throw new Error("Missing required URI.\nUsage: pimedia media import <uri> [--out path]");
			const out = await call("/app/media/import", {
				uri: pos[0],
				destPath: flags.out ? resolve(String(flags.out)) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "save") {
			const path = requireSource(pos, "pimedia media save <file> [--name filename] [--album name] [--no-overwrite]");
			const out = await call(
				"/app/media/save",
				compactObject({
					path,
					displayName: flags.name,
					album: flags.album,
					overwrite: flags["no-overwrite"] ? false : flags.overwrite !== undefined ? Boolean(flags.overwrite) : true,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
	}

	if (group === "lint") {
		const rawTarget = pos[0] || "index.html";
		const target = resolve(rawTarget);
		const htmlPath = existsSync(target) && statSync(target).isDirectory() ? join(target, "index.html") : /\.html?$/i.test(target) ? target : join(target, "index.html");
		const html = await readFile(htmlPath, "utf8");
		const lintResult = await runUpstreamLint(html, { filePath: htmlPath });
		if (!lintResult) throw new Error("Bundled runtime/hf-lint.mjs.br not found.");
		console.log(JSON.stringify({ filePath: htmlPath, ...lintResult }, null, 2));
		return;
	}

	if (group === "studio" || group === "render") {
		if (sub === "cache-clear" || sub === "cache_clear") {
			console.log(JSON.stringify(await call("/app/studio/cache_clear", {}), null, 2));
			return;
		}
		const body = await buildStudioBody(pos[0], flags);
		if (sub === "check") {
			const htmlCandidate = body.htmlPath || (body.projectDir ? join(body.projectDir, "index.html") : null);
			let upstreamLint = null;
			if (htmlCandidate && existsSync(htmlCandidate)) {
				try {
					upstreamLint = await runUpstreamLint(await readFile(htmlCandidate, "utf8"), { filePath: htmlCandidate });
				} catch {
					upstreamLint = null;
				}
			}
			if (flags.offline) {
				const html = htmlCandidate && existsSync(htmlCandidate) ? await readFile(htmlCandidate, "utf8") : "";
				console.log(
					JSON.stringify(
						{
							ok: upstreamLint ? upstreamLint.ok : true,
							offline: true,
							filePath: htmlCandidate,
							timeline: html ? parseHtmlTimeline(html) : null,
							upstreamLint,
						},
						null,
						2,
					),
				);
				return;
			}
			const bridgeRes = await call("/app/studio/check", body);
			if (upstreamLint && bridgeRes && typeof bridgeRes === "object") {
				bridgeRes.upstreamLint = upstreamLint;
			}
			console.log(JSON.stringify(bridgeRes, null, 2));
			return;
		}
		if (sub === "still" || sub === "pdf") {
			const rawMultiAt = flags.at ?? flags.time ?? flags["time-ms"] ?? flags.timeMs;
			const rawStillOut = flags.out ?? flags.output;
			if (sub === "still" && (flags.range !== undefined || flags.review || (flags.frames !== undefined && rawMultiAt === undefined))) {
				let timesMs;
				if (flags.range !== undefined) {
					timesMs = computeRangeTimestampsMs(flags.range, flags.frames ?? 8);
				} else {
					const htmlTarget = body.htmlPath || (body.projectDir ? join(body.projectDir, "index.html") : null);
					const htmlText = htmlTarget && existsSync(htmlTarget) ? await readFile(htmlTarget, "utf8") : "";
					timesMs = computeReviewTimestampsMs(htmlText, Number(flags.frames) || 10, {
						noEnd: Boolean(flags["no-end"]),
						evenOnly: !flags.review && flags.frames !== undefined,
					});
				}
				const ext = flags.format ? String(flags.format).toLowerCase() : "png";
				const defaultDir = body.projectDir
					? join(body.projectDir, ".hyperframes", "artifacts", "snapshots")
					: resolve(process.cwd(), ".hyperframes", "artifacts", "snapshots");
				const outDir = rawStillOut ? resolve(String(rawStillOut)) : defaultDir;
				await mkdir(outDir, { recursive: true });
				const outputPaths = timesMs.map((tMs, idx) => {
					const secLabel = Number((tMs / 1000).toFixed(3));
					return join(outDir, `frame-${String(idx).padStart(2, "0")}-at-${secLabel}s.${ext}`);
				});
				const batchBody = {
					...body,
					timesMs,
					outputDir: outDir,
					outputPaths,
				};
				delete batchBody.timeMs;
				delete batchBody.outputPath;
				const res = await call("/app/studio/still", batchBody);
				const done = res.jobId ? await waitJob(res.jobId) : res;
				console.log(JSON.stringify(done, null, 2));
				return;
			}
			if (sub === "still" && rawMultiAt !== undefined && String(rawMultiAt).includes(",")) {
				const rawList = String(rawMultiAt)
					.split(",")
					.map((s) => s.trim())
					.filter(Boolean);
				const timesMs = rawList.map((t) => parseDurationMs(t, "auto", "at"));
				const ext = flags.format ? String(flags.format).toLowerCase() : "png";
				const outDir = rawStillOut ? resolve(String(rawStillOut)) : resolve(process.cwd(), "stills");
				await mkdir(outDir, { recursive: true });
				const outputPaths = timesMs.map((tMs, idx) => {
					const secLabel = Number((tMs / 1000).toFixed(3));
					return join(outDir, `frame-${String(idx).padStart(2, "0")}-at-${secLabel}s.${ext}`);
				});
				const batchBody = {
					...body,
					timesMs,
					outputDir: outDir,
					outputPaths,
				};
				delete batchBody.timeMs;
				delete batchBody.outputPath;
				const res = await call("/app/studio/still", batchBody);
				const done = res.jobId ? await waitJob(res.jobId) : res;
				console.log(JSON.stringify(done, null, 2));
				return;
			}
			const out = await call(`/app/studio/${sub}`, body);
			console.log(JSON.stringify(out.jobId ? await waitJob(out.jobId) : out, null, 2));
			return;
		}
		if (sub === "preview" || sub === "render" || sub === "video") {
			const ep = sub === "preview" ? "/app/studio/preview" : "/app/studio/render";
			const started = await call(ep, body);
			const done = started.jobId ? await waitJob(started.jobId) : started;
			console.log(JSON.stringify(done, null, 2));
			return;
		}
	}

	throw new Error(`Unknown command: ${group} ${sub || ""}`);
}

const isEntryPoint = (() => {
	try {
		return Boolean(process.argv[1]) && realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url));
	} catch {
		return false;
	}
})();

if (isEntryPoint) {
	main().catch((err) => {
		console.error(err?.message || String(err));
		process.exit(1);
	});
}
