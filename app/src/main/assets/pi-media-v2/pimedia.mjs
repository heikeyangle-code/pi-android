#!/usr/bin/env node
/**
 * pimedia — Zero-dependency dual-system (PRoot Ubuntu + native Termux) CLI
 * for Pi Android native MediaStore, HyperFrames hardware renderer,
 * official 456-component HyperFrames registry index, color-grading resolver,
 * HTML media-treatment writer, and 20 bundled offline SFX.
 */
import { existsSync } from "node:fs";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";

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
	const data = text ? JSON.parse(text) : {};
	if (!res.ok || data.ok === false) {
		const msg = data.reason || data.error || `HTTP ${res.status}`;
		throw new Error(data.hint ? `[${data.code || res.status}] ${msg}\nHint: ${data.hint}` : `[${data.code || res.status}] ${msg}`);
	}
	return data;
}

async function waitJob(jobId) {
	let lastPct = -1;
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
}

async function findSkillAsset(relPath) {
	const cfg = await loadBridgeConfig().catch(() => null);
	const skillDirs = [];
	if (typeof cfg?.skillsDir === "string" && cfg.skillsDir.length > 0) {
		skillDirs.push(cfg.skillsDir);
	}
	if (Array.isArray(cfg?.skillPaths)) {
		for (const p of cfg.skillPaths) {
			if (typeof p !== "string") continue;
			skillDirs.push(p.endsWith("/SKILL.md") ? dirname(dirname(p)) : p);
		}
	}
	const candidates = [
		...skillDirs.map((d) => join(d, relPath)),
		join(homedir(), ".pi", "agent", ".builtin-skills", relPath),
		join("/root/.pi/agent/.builtin-skills", relPath),
	];
	for (const p of candidates) {
		if (existsSync(p)) return p;
	}
	return null;
}

async function loadRegistryIndex() {
	const p = await findSkillAsset(join("hyperframes", "registry.json"));
	if (!p) throw new Error("Bundled hyperframes registry.json not found.");
	return JSON.parse(await readFile(p, "utf8"));
}

function registryFolderForType(type) {
	if (String(type).includes("example")) return "examples";
	if (String(type).includes("block")) return "blocks";
	return "components";
}

function parseFlags(argv) {
	const pos = [];
	const flags = {};
	for (let i = 0; i < argv.length; i++) {
		const a = argv[i];
		if (a.startsWith("--")) {
			const eq = a.indexOf("=");
			if (eq > 0) {
				flags[a.slice(2, eq)] = a.slice(eq + 1);
			} else if (i + 1 < argv.length && !argv[i + 1].startsWith("-")) {
				flags[a.slice(2)] = argv[++i];
			} else {
				flags[a.slice(2)] = true;
			}
		} else if (a === "-o" && i + 1 < argv.length) {
			flags.out = argv[++i];
		} else {
			pos.push(a);
		}
	}
	return { pos, flags };
}

function resolveMaybeLocal(raw) {
	if (!raw) return raw;
	if (/^(content|https?):\/\//i.test(raw)) return raw;
	return resolve(raw);
}

const CORE_GRADE_PRESETS = {
	"warm-daylight": { preset: "warm-daylight", intensity: 1 },
	"cool-twilight": { preset: "cool-twilight", intensity: 1 },
	"teal-orange-blockbuster": { preset: "teal-orange-blockbuster", intensity: 0.85 },
	"bleach-bypass": { preset: "bleach-bypass", intensity: 0.8 },
	"film-fade": { preset: "film-fade", intensity: 0.75 },
	vivid: { preset: "vivid", intensity: 1 },
	noir: { preset: "noir", intensity: 1 },
	"vintage-warm": { preset: "vintage-warm", intensity: 0.9 },
	"crisp-clean": { preset: "crisp-clean", intensity: 1 },
	"ins-clear": { preset: "ins-clear", intensity: 1 },
	"golden-hour": { preset: "golden-hour", intensity: 0.95 },
	cyberpunk: { preset: "cyberpunk", intensity: 0.9 },
	"muted-editorial": { preset: "muted-editorial", intensity: 0.85 },
};

function matchGradeIntent(intentRaw) {
	const q = String(intentRaw || "").toLowerCase();
	if (!q) return CORE_GRADE_PRESETS["warm-daylight"];
	if (q.includes("ins")) return CORE_GRADE_PRESETS["ins-clear"];
	if (q.includes("teal") || q.includes("orange") || q.includes("blockbuster")) return CORE_GRADE_PRESETS["teal-orange-blockbuster"];
	if (q.includes("bleach")) return CORE_GRADE_PRESETS["bleach-bypass"];
	if (q.includes("fade") || q.includes("washed") || q.includes("vintage")) return CORE_GRADE_PRESETS["film-fade"];
	if (q.includes("cool") || q.includes("twilight") || q.includes("blue") || q.includes("night")) return CORE_GRADE_PRESETS["cool-twilight"];
	if (q.includes("noir") || q.includes("bw") || q.includes("black and white") || q.includes("mono")) return CORE_GRADE_PRESETS.noir;
	if (q.includes("cyber")) return CORE_GRADE_PRESETS.cyberpunk;
	if (q.includes("golden") || q.includes("sunset")) return CORE_GRADE_PRESETS["golden-hour"];
	if (q.includes("crisp") || q.includes("clean") || q.includes("sharp")) return CORE_GRADE_PRESETS["crisp-clean"];
	if (q.includes("vivid") || q.includes("pop") || q.includes("punch")) return CORE_GRADE_PRESETS.vivid;
	if (q.includes("muted") || q.includes("editorial")) return CORE_GRADE_PRESETS["muted-editorial"];
	return CORE_GRADE_PRESETS["warm-daylight"];
}

function escapeHtmlAttrSingle(str) {
	return String(str).replace(/'/g, "&#39;");
}

function applyAttrToHtmlSelector(html, selector, attrName, attrValueOrNull) {
	const sel = String(selector || "").trim();
	let tagRegex;
	if (sel.startsWith("#")) {
		const id = sel.slice(1).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
		tagRegex = new RegExp(`(<[a-zA-Z][a-zA-Z0-9-]*\\b[^>]*\\bid\\s*=\\s*["']${id}["'][^>]*)(>)`, "i");
	} else if (sel.startsWith(".")) {
		const cls = sel.slice(1).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
		tagRegex = new RegExp(`(<[a-zA-Z][a-zA-Z0-9-]*\\b[^>]*\\bclass\\s*=\\s*["'][^"']*\\b${cls}\\b[^"']*["'][^>]*)(>)`, "i");
	} else {
		const tag = sel.replace(/[.*+?^${}()|[\]\\]/g, "\\$&") || "video|img";
		tagRegex = new RegExp(`(<(?:${tag})\\b[^>]*)(>)`, "i");
	}
	const m = tagRegex.exec(html);
	if (!m) return { matched: false, html };
	let openHead = m[1];
	const closeBracket = m[2];
	const attrRe = new RegExp(`\\s+${attrName}\\s*=\\s*(?:'[^']*'|"[^"]*")`, "gi");
	openHead = openHead.replace(attrRe, "");
	if (attrValueOrNull !== null) {
		openHead += ` ${attrName}='${escapeHtmlAttrSingle(attrValueOrNull)}'`;
	}
	const updated = html.slice(0, m.index) + openHead + closeBracket + html.slice(m.index + m[0].length);
	return { matched: true, html: updated };
}

function parseHtmlTimeline(html) {
	const rootMatch = html.match(/<[^>]*data-composition-id=["']([^"']+)["'][^>]*>/i);
	const attr = (tag, name) => {
		const m = tag.match(new RegExp(`${name}=["']([^"']+)["']`, "i"));
		return m ? m[1] : null;
	};
	const rootTag = rootMatch ? rootMatch[0] : "";
	const clips = [];
	const clipRe = /<([a-zA-Z0-9-]+)\b([^>]*\b(?:data-start|class=["'][^"']*\bclip\b)[^>]*)>/gi;
	let cm;
	while ((cm = clipRe.exec(html)) !== null) {
		const full = cm[0];
		clips.push({
			tag: cm[1].toLowerCase(),
			id: attr(full, "id"),
			src: attr(full, "src"),
			start: attr(full, "data-start") !== null ? Number(attr(full, "data-start")) : 0,
			duration: attr(full, "data-duration") !== null ? Number(attr(full, "data-duration")) : null,
			colorGrading: attr(full, "data-color-grading"),
		});
	}
	return {
		compositionId: attr(rootTag, "data-composition-id") || "root",
		width: Number(attr(rootTag, "data-width") || 1080),
		height: Number(attr(rootTag, "data-height") || 1920),
		fps: Number(attr(rootTag, "data-fps") || 30),
		duration: Number(attr(rootTag, "data-duration") || 3),
		clips,
	};
}

async function main() {
	const rawArgs = process.argv.slice(2);
	let [group, sub, ...rest] = rawArgs;
	if (!group || group === "-h" || group === "--help") {
		console.log(
			[
				"pimedia — Pi Android native media, HyperFrames & registry CLI",
				"  pimedia health",
				"  pimedia media <find|probe|frames|contact_sheet|image|import|save> [args...]",
				"  pimedia render <check|still|preview|video> <projectOrHtml> [args...]",
				"  pimedia snapshot <projectOrHtml> [--at <sec>] [--range <a,b>] [-o <out>]",
				"  pimedia timeline <projectOrHtml> [--json]",
				"  pimedia sfx [query]",
				"  pimedia media-use resolve --type <grade|lut|sfx> [--intent <text>] [--params <json>] [--json]",
				"  pimedia media-treatment [--capabilities] [--project <dir>] [--file index.html] --selector <css> [--grading <json|file>] [--apply|--clear|--dry-run]",
				"  pimedia registry search [query] [--type component|block|example] [--limit 30]",
				"  pimedia registry add <name> [destDir]",
				"  pimedia catalog [--query <q>] [--type component|block|example] [--limit 30]",
				"  pimedia add <name> [destDir]",
			].join("\n"),
		);
		return;
	}

	if (group === "health") {
		console.log(JSON.stringify(await call("/app/health"), null, 2));
		return;
	}

	// Official HyperFrames skill aliases
	if (group === "catalog") {
		rest = rawArgs.slice(1);
		group = "registry";
		sub = "search";
	} else if (group === "add") {
		rest = rawArgs.slice(1);
		group = "registry";
		sub = "add";
	} else if (group === "check") {
		rest = rawArgs.slice(1);
		group = "render";
		sub = "check";
	}

	const { pos, flags } = parseFlags(rest);

	if (group === "sfx") {
		const manifestPath = await findSkillAsset(join("media-audio-sfx", "assets", "sfx", "manifest.json"));
		if (!manifestPath) throw new Error("Bundled SFX manifest.json not found.");
		const manifest = JSON.parse(await readFile(manifestPath, "utf8"));
		const items = Array.isArray(manifest.items) ? manifest.items : Object.entries(manifest).map(([k, v]) => ({ name: k, ...(typeof v === "object" ? v : { description: v }) }));
		const q = String(flags.query || pos[0] || sub || "").toLowerCase();
		const hits = q && q !== "list" ? items.filter((it) => JSON.stringify(it).toLowerCase().includes(q)) : items;
		console.log(JSON.stringify({ sfxDir: dirname(manifestPath), count: hits.length, items: hits }, null, 2));
		return;
	}

	if (group === "timeline") {
		const target = resolve(sub && !sub.startsWith("-") ? sub : pos[0] || "index.html");
		const htmlPath = target.endsWith(".html") ? target : join(target, "index.html");
		const html = await readFile(htmlPath, "utf8");
		console.log(JSON.stringify(parseHtmlTimeline(html), null, 2));
		return;
	}

	if (group === "snapshot") {
		const project = resolveMaybeLocal(sub && !sub.startsWith("-") ? sub : pos[0] || ".");
		const atSec = flags.at !== undefined ? Number(flags.at) : 0;
		const timeMs = Number.isFinite(atSec) ? Math.max(0, Math.round(atSec * 1000)) : 0;
		if (flags.range) {
			const started = await call("/app/render/preview", {
				project,
				outputPath: flags.out ? resolve(flags.out) : undefined,
				verifyFrames: 6,
			});
			const done = await waitJob(started.jobId);
			console.log(JSON.stringify(done, null, 2));
			return;
		}
		const started = await call("/app/render/still", {
			project,
			timeMs,
			outputPath: flags.out ? resolve(flags.out) : undefined,
			format: flags.format || "png",
		});
		const done = await waitJob(started.jobId);
		console.log(JSON.stringify(done, null, 2));
		return;
	}

	if (group === "media-use" && sub === "resolve") {
		const type = String(flags.type || "grade").toLowerCase();
		if (type === "sfx") {
			const manifestPath = await findSkillAsset(join("media-audio-sfx", "assets", "sfx", "manifest.json"));
			const manifest = manifestPath ? JSON.parse(await readFile(manifestPath, "utf8")) : {};
			console.log(JSON.stringify({ type: "sfx", sfxDir: manifestPath ? dirname(manifestPath) : null, intent: flags.intent || "", manifest }, null, 2));
			return;
		}
		let payload;
		if (flags.params) {
			const params = JSON.parse(String(flags.params));
			payload = { intensity: 1, params };
		} else {
			payload = matchGradeIntent(flags.intent);
		}
		console.log(JSON.stringify(payload, null, 2));
		return;
	}

	if (group === "media-treatment") {
		const allFlags = parseFlags(rawArgs.slice(1)).flags;
		if (allFlags.capabilities || allFlags.capability) {
			console.log(
				JSON.stringify(
					{
						runtime: "pi-android-webview-native",
						presets: Object.keys(CORE_GRADE_PRESETS),
						controls: {
							intensity: [0, 1],
							exposure: [-2, 2],
							contrast: [-1, 1],
							saturation: [-1, 1],
							temperature: [-1, 1],
							tint: [-1, 1],
							blacks: [-1, 1],
							sepia: [0, 1],
							blur: [0, 1],
							sharpen: [0, 1],
						},
						cssProperties: ["--hf-color-grading-intensity", "--hf-color-grading-exposure", "--hf-color-grading-blur"],
					},
					null,
					2,
				),
			);
			return;
		}
		const projDir = resolve(String(allFlags.project || "."));
		const htmlFile = resolve(projDir, String(allFlags.file || "index.html"));
		const selector = String(allFlags.selector || "");
		if (!selector) throw new Error("Usage: pimedia media-treatment --project . --file index.html --selector <css> --grading <json|file> --apply");
		const original = await readFile(htmlFile, "utf8");
		let gradingStr = null;
		if (!allFlags.clear) {
			const rawG = String(allFlags.grading || "");
			if (!rawG) throw new Error("Missing --grading <json|file> or --clear");
			const textG = rawG.trim().startsWith("{") ? rawG : await readFile(resolve(projDir, rawG), "utf8");
			JSON.parse(textG);
			gradingStr = JSON.stringify(JSON.parse(textG));
		}
		const res = applyAttrToHtmlSelector(original, selector, "data-color-grading", gradingStr);
		if (!res.matched) throw new Error(`Selector not found in ${htmlFile}: ${selector}`);
		if (allFlags.apply && !allFlags["dry-run"]) {
			await writeFile(htmlFile, res.html, "utf8");
		}
		console.log(JSON.stringify({ ok: true, file: htmlFile, selector, applied: Boolean(allFlags.apply && !allFlags["dry-run"]), cleared: Boolean(allFlags.clear), grading: gradingStr ? JSON.parse(gradingStr) : null }, null, 2));
		return;
	}

	if (group === "registry") {
		const reg = await loadRegistryIndex();
		const items = Array.isArray(reg.items) ? reg.items : [];
		if (sub === "search" || sub === "list") {
			const q = String(flags.query || pos[0] || "").toLowerCase();
			const typeFilter = flags.type ? String(flags.type).toLowerCase() : "";
			const tagFilter = flags.tag ? String(flags.tag).toLowerCase() : "";
			const limit = flags.limit ? Number(flags.limit) : 30;
			const tokens = q.split(/\s+/).filter(Boolean);
			const hits = items
				.filter((it) => {
					const hay = `${it.name || ""} ${(it.tags || []).join(" ")}`.toLowerCase();
					const matchQ = tokens.length === 0 || tokens.every((tk) => hay.includes(tk));
					const matchType = !typeFilter || String(it.type).toLowerCase().includes(typeFilter);
					const matchTag = !tagFilter || hay.includes(tagFilter);
					return matchQ && matchType && matchTag;
				})
				.slice(0, limit);
			console.log(JSON.stringify({ total: items.length, count: hits.length, items: hits }, null, 2));
			return;
		}
		if (sub === "add") {
			const name = pos[0];
			if (!name) throw new Error("Usage: pimedia registry add <name> [destDir]");
			const entry = items.find((it) => it.name === name);
			if (!entry) throw new Error(`Registry item not found: ${name}`);
			const folder = registryFolderForType(entry.type);
			const apiUrl = `https://api.github.com/repos/heygen-com/hyperframes/contents/registry/${folder}/${name}`;
			const res = await fetch(apiUrl, { headers: { "User-Agent": "pi-android-pimedia" } });
			if (!res.ok) throw new Error(`GitHub API ${res.status} fetching ${apiUrl}`);
			const files = await res.json();
			const destBase = resolve(pos[1] || join(process.cwd(), "compositions", name));
			const written = [];
			for (const f of Array.isArray(files) ? files : []) {
				if (f.type !== "file" || !f.download_url) continue;
				const content = await (await fetch(f.download_url, { headers: { "User-Agent": "pi-android-pimedia" } })).text();
				const outPath = join(destBase, f.name);
				await mkdir(dirname(outPath), { recursive: true });
				await writeFile(outPath, content, "utf8");
				written.push(outPath);
			}
			console.log(JSON.stringify({ name, type: entry.type, destDir: destBase, files: written }, null, 2));
			return;
		}
	}

	if (group === "media") {
		if (sub === "find" || sub === "list") {
			const out = await call("/app/media/list", {
				type: flags.type || "all",
				query: flags.query,
				album: flags.album,
				limit: flags.limit !== undefined ? Number(flags.limit) : 40,
				offset: flags.offset ? Number(flags.offset) : 0,
				sortBy: flags.sortBy || flags["sort-by"],
				sortOrder: flags.sortOrder || flags["sort-order"],
				minDurationMs: flags["min-duration"] ? Number(flags["min-duration"]) : undefined,
				maxDurationMs: flags["max-duration"] ? Number(flags["max-duration"]) : undefined,
				minWidth: flags["min-width"] ? Number(flags["min-width"]) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "albums") {
			console.log(JSON.stringify(await call("/app/media/albums", { type: flags.type || "all" }), null, 2));
			return;
		}
		if (sub === "probe" || sub === "inspect") {
			console.log(JSON.stringify(await call("/app/media/inspect", { source: resolveMaybeLocal(pos[0]) }), null, 2));
			return;
		}
		if (sub === "frames") {
			const timestampsMs = flags.times ? String(flags.times).split(",").map(Number).filter(Number.isFinite) : [];
			const out = await call("/app/media/frames", {
				source: resolveMaybeLocal(pos[0]),
				timestampsMs,
				intervalMs: flags.interval ? Number(flags.interval) : 0,
				exact: Boolean(flags.exact),
				maxWidth: flags.width ? Number(flags.width) : 720,
				outputDir: flags.out ? resolve(flags.out) : undefined,
				format: flags.format || "jpg",
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "strip") {
			const timestampsMs = flags.times ? String(flags.times).split(",").map(Number).filter(Number.isFinite) : [];
			const out = await call("/app/media/strip", {
				source: resolveMaybeLocal(pos[0]),
				buckets: flags.buckets ? Number(flags.buckets) : 12,
				timestampsMs,
				beatAligned: Boolean(flags["beat-aligned"] || flags.beatAligned),
				columns: flags.cols || flags.columns ? Number(flags.cols || flags.columns) : 0,
				tileWidth: flags.width ? Number(flags.width) : 240,
				outputPath: flags.out ? resolve(flags.out) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "contact_sheet" || sub === "contact-sheet") {
			const out = await call("/app/media/contact_sheet", {
				source: resolveMaybeLocal(pos[0]),
				columns: flags.cols || flags.columns ? Number(flags.cols || flags.columns) : 4,
				rows: flags.rows ? Number(flags.rows) : 3,
				tileWidth: flags.width ? Number(flags.width) : 320,
				outputPath: flags.out ? resolve(flags.out) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "scene_cuts" || sub === "scene-cuts") {
			const out = await call("/app/media/scene_cuts", {
				source: resolveMaybeLocal(pos[0]),
				generateContactSheet: Boolean(flags.sheet),
				outputPath: flags.out ? resolve(flags.out) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "scan") {
			const out = await call("/app/media/scan", {
				source: resolveMaybeLocal(pos[0]),
				stepMs: flags.step ? Number(flags.step) : 100,
				maxSamples: flags["max-samples"] ? Number(flags["max-samples"]) : 180,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "analyze_audio" || sub === "analyze-audio") {
			const out = await call("/app/media/analyze_audio", {
				source: resolveMaybeLocal(pos[0]),
				computeBeats: flags["no-beats"] ? false : true,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "exif") {
			const out = await call("/app/media/exif", {
				source: resolveMaybeLocal(pos[0]),
				stripAll: Boolean(flags.strip || flags.stripAll),
				outputPath: flags.out ? resolve(flags.out) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "import") {
			const out = await call("/app/media/import", {
				uri: pos[0],
				destPath: flags.out ? resolve(flags.out) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "save") {
			const out = await call("/app/media/save", {
				path: resolveMaybeLocal(pos[0]),
				displayName: flags.name,
				album: flags.album,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
	}

	if (group === "studio" || group === "render") {
		if (sub === "cache-clear" || sub === "cache_clear") {
			console.log(JSON.stringify(await call("/app/studio/cache_clear", {}), null, 2));
			return;
		}
		const target = pos[0] ? resolveMaybeLocal(pos[0]) : undefined;
		const body = {
			htmlPath: target && !target.endsWith(".json") ? target : undefined,
			projectDir: target && !target.endsWith(".html") && !target.endsWith(".json") ? target : undefined,
			width: flags.width ? Number(flags.width) : undefined,
			height: flags.height ? Number(flags.height) : undefined,
			fps: flags.fps ? Number(flags.fps) : undefined,
			durationMs: flags.duration ? Number(flags.duration) : undefined,
			timeMs: flags.at ? Number(flags.at) : 0,
			outputPath: flags.out ? resolve(flags.out) : undefined,
			videoMime: flags.codec === "hevc" || flags.codec === "h265" ? "video/hevc" : (flags.codec === "avc" || flags.codec === "h264" ? "video/avc" : undefined),
			bitrate: flags.bitrate ? Number(flags.bitrate) : undefined,
			format: flags.format,
			verifyFrames: flags.verify !== undefined ? Number(flags.verify) : undefined,
			draft: Boolean(flags.draft),
			saveToGallery: Boolean(flags.save),
			album: flags.album,
		};
		if (target && target.endsWith(".json")) {
			const jsonSpec = JSON.parse(await readFile(target, "utf8"));
			Object.assign(body, jsonSpec);
			delete body.htmlPath;
			delete body.projectDir;
		}
		if (sub === "check") {
			console.log(JSON.stringify(await call("/app/studio/check", body), null, 2));
			return;
		}
		if (sub === "still" || sub === "pdf") {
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

main().catch((err) => {
	console.error(err?.message || String(err));
	process.exit(1);
});
