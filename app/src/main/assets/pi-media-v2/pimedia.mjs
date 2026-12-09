#!/usr/bin/env node
/**
 * pimedia — Zero-dependency dual-system (PRoot Ubuntu + native Termux) CLI
 * for Pi Android native MediaStore, 4-Tier Media3/HyperFrames hardware Studio,
 * 100% offline 456-item HyperFrames registry (catalog-index.json + registry-bundle.json.br),
 * 3 official CSS themes, color-grading resolver, and 19 bundled offline SFX MP3s.
 */
import { existsSync } from "node:fs";
import { copyFile, mkdir, readdir, readFile, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { brotliDecompressSync } from "node:zlib";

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
	cinema: { preset: "cinema", exposure: 0.05, contrast: 1.12, saturation: 1.08, warmth: 0.08, vignette: 0.28 },
	warm: { preset: "warm", exposure: 0.06, contrast: 1.05, saturation: 1.12, warmth: 0.24, vignette: 0.14 },
	cool: { preset: "cool", exposure: -0.02, contrast: 1.1, saturation: 1.05, warmth: -0.22, vignette: 0.22 },
	vivid: { preset: "vivid", exposure: 0.04, contrast: 1.14, saturation: 1.28, warmth: 0.04, vignette: 0.08 },
	noir: { preset: "noir", exposure: 0.0, contrast: 1.25, saturation: 0.0, warmth: 0.0, vignette: 0.35 },
	vintage: { preset: "vintage", exposure: -0.04, contrast: 0.94, saturation: 0.84, warmth: 0.18, vignette: 0.3 },
};

function matchGradeIntent(intentRaw) {
	const q = String(intentRaw || "").toLowerCase();
	if (!q) return CORE_GRADE_PRESETS.cinema;
	if (q.includes("noir") || q.includes("bw") || q.includes("mono") || q.includes("black and white")) return CORE_GRADE_PRESETS.noir;
	if (q.includes("vintage") || q.includes("film") || q.includes("fade") || q.includes("retro")) return CORE_GRADE_PRESETS.vintage;
	if (q.includes("cool") || q.includes("nordic") || q.includes("cyber") || q.includes("night") || q.includes("blue")) return CORE_GRADE_PRESETS.cool;
	if (q.includes("warm") || q.includes("golden") || q.includes("sunset") || q.includes("daylight")) return CORE_GRADE_PRESETS.warm;
	if (q.includes("vivid") || q.includes("pop") || q.includes("punch") || q.includes("crisp")) return CORE_GRADE_PRESETS.vivid;
	return CORE_GRADE_PRESETS.cinema;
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
			start: attr(full, "data-start") !== null ? attr(full, "data-start") : "0",
			duration: attr(full, "data-duration"),
			grade: attr(full, "data-grade") || attr(full, "data-color-grading"),
		});
	}
	return {
		compositionId: attr(rootTag, "data-composition-id") || "root",
		width: Number(attr(rootTag, "data-width") || 1080),
		height: Number(attr(rootTag, "data-height") || 1920),
		fps: Number(attr(rootTag, "data-fps") || 30),
		duration: attr(rootTag, "data-duration") || "3s",
		clips,
	};
}

async function main() {
	const rawArgs = process.argv.slice(2);
	let [group, sub, ...rest] = rawArgs;
	if (!group || group === "-h" || group === "--help") {
		console.log(
			[
				"pimedia — Pi Android V4 Native Media, 4-Tier Studio & Offline HyperFrames CLI",
				"  pimedia health",
				"  pimedia catalog [--query <q>] [--tag <tag>] [--type component|block|example] [--limit 30] [--json]",
				"  pimedia add <name> [destDir] [--vars '{...}'] [--remote] [--json]   (456 items 100% offline!)",
				"  pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
				"  pimedia sfx [list | path <name> | <query>]                           (19 bundled offline MP3s)",
				"  pimedia check|still|preview|render|pdf|cache-clear <projectOrHtmlOrJson> [flags...]",
				"  pimedia media <list|albums|probe|frames|strip|contact-sheet|scene-cuts|scan|analyze-audio|exif|import|save> [args...]",
				"  pimedia timeline <projectOrHtml>",
			].join("\n"),
		);
		return;
	}

	if (group === "health") {
		console.log(JSON.stringify(await call("/app/health"), null, 2));
		return;
	}

	// Universal --help / -h support on ANY subcommand (e.g. `pimedia render --help`, `pimedia media exif --help`)
	if (rawArgs.slice(1).some((a) => a === "--help" || a === "-h")) {
		const helpMap = {
			media: [
				"pimedia media <subcommand> [source] [flags]",
				"  list|find [--type all|image|video|audio] [--query q] [--album a] [--limit 40]",
				"  albums [--type all|image|video|audio]",
				"  probe|inspect <source>",
				"  frames <source> [--times 0,1000,2000] [--interval 1000] [--exact] [--width 720] [--out dir]",
				"  strip <source> [--buckets 12] [--beat-aligned] [--cols 4] [--width 240] [--out file]",
				"  contact-sheet <source> [--cols 4] [--rows 3] [--frames-per-source 6] [--width 320] [--out file]",
				"  scene-cuts <source> [--sheet] [--out file]",
				"  scan <source> [--step 100] [--max-samples 180]",
				"  analyze-audio <source> [--no-beats]",
				"  exif <source> [--strip] [--in-place] [--out file]   (omit --strip to read EXIF)",
				"  import <uri> [--out path]",
				"  save <file> [--name filename] [--album name]",
			].join("\n"),
			render: [
				"pimedia render|studio <check|still|preview|render|pdf|cache-clear> <project|html|spec.json> [flags]",
				"  pimedia render <project|html|spec.json> --out out.mp4 [--width W] [--height H] [--fps 30] [--duration ms] [--codec h264|h265] [--verify 3]",
				"  pimedia render still <project|html|spec.json> --at 1.5 --out frame.png",
				"  pimedia render pdf <project|html> --out doc.pdf",
				"  pimedia render check <project|html|spec.json>",
				"  pimedia render preview <project|html|spec.json> [--draft] [--out out.mp4]",
				"  pimedia render cache-clear",
			].join("\n"),
			studio: [
				"pimedia studio <check|still|preview|render|pdf|cache-clear> <project|html|spec.json> [flags]",
				"  check       Validate HTML or timeline spec without encoding",
				"  still       Render a single frame (--at <sec|ms> --out frame.png)",
				"  preview     Fast 720p preview or --draft (.pi-comp.json)",
				"  render      Full hardware render (--out out.mp4 --codec h264|h265 --verify 3)",
				"  pdf         Export HTML document to paginated PDF (--out doc.pdf)",
				"  cache-clear Clear Studio segment cache",
			].join("\n"),
			registry: "pimedia catalog [--query q] [--tag t] [--type component|block|example] [--limit 30]\npimedia add <name> [destDir] [--vars '{...}'] [--remote]",
			catalog: "pimedia catalog [--query q] [--tag t] [--type component|block|example] [--limit 30]",
			add: "pimedia add <name> [destDir] [--vars '{...}'] [--remote]",
			sfx: "pimedia sfx [list | path <name> | <query>]",
			theme: "pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
			themes: "pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
		};
		console.log(helpMap[group] || `Usage: pimedia ${group} [args...] (run 'pimedia --help' for all commands)`);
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
	} else if (["check", "still", "preview", "pdf", "cache-clear", "cache_clear"].includes(group)) {
		sub = group;
		rest = rawArgs.slice(1);
		group = "studio";
	} else if (group === "render" && !["check", "still", "preview", "video", "render", "pdf", "cache-clear", "cache_clear"].includes(sub)) {
		rest = rawArgs.slice(1);
		group = "studio";
		sub = "render";
	} else if (group === "snapshot") {
		rest = rawArgs.slice(1);
		group = "studio";
		sub = "still";
	}

	const { pos, flags } = parseFlags(rest);

	if (group === "themes" || group === "theme") {
		const themesDir = await findSkillAsset(join("hyperframes", "themes"));
		if (!themesDir) throw new Error("Bundled hyperframes themes directory not found.");
		const files = (await readdir(themesDir)).filter((f) => f.endsWith(".css")).sort();
		const targetName = group === "theme" ? (sub && !sub.startsWith("-") ? sub : pos[0]) : null;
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
		const destDir = resolve(pos[group === "theme" && sub && !sub.startsWith("-") ? 0 : 1] || process.cwd());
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
		const q = String(flags.query || pos[0] || (sub && sub !== "list" ? sub : "") || "").toLowerCase();
		const hits = q ? items.filter((it) => JSON.stringify(it).toLowerCase().includes(q)) : items;
		console.log(JSON.stringify({ sfxDir, count: hits.length, items: hits }, null, 2));
		return;
	}

	if (group === "timeline") {
		const target = resolve(sub && !sub.startsWith("-") ? sub : pos[0] || "index.html");
		const htmlPath = target.endsWith(".html") ? target : join(target, "index.html");
		const html = await readFile(htmlPath, "utf8");
		console.log(JSON.stringify(parseHtmlTimeline(html), null, 2));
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
		const payload = flags.params ? { intensity: 1, params: JSON.parse(String(flags.params)) } : matchGradeIntent(flags.intent);
		console.log(JSON.stringify(payload, null, 2));
		return;
	}

	if (group === "media-treatment") {
		const allFlags = parseFlags(rawArgs.slice(1)).flags;
		if (allFlags.capabilities || allFlags.capability) {
			console.log(
				JSON.stringify(
					{
						runtime: "pi-android-studio-v4",
						presets: Object.keys(CORE_GRADE_PRESETS),
						controls: { exposure: [-2, 2], contrast: [0, 3], saturation: [0, 3], warmth: [-1, 1], vignette: [0, 1] },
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
		const items = await loadCatalogItems();
		if (sub === "search" || sub === "list") {
			const q = String(flags.query || pos[0] || "").toLowerCase().trim();
			const typeFilter = flags.type ? String(flags.type).toLowerCase() : "";
			const tagFilter = flags.tag ? String(flags.tag).toLowerCase() : "";
			const limit = flags.limit ? Number(flags.limit) : 30;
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
			const name = pos[0];
			if (!name) throw new Error("Usage: pimedia add <name> [destDir] [--vars '{...}'] [--remote]");
			const entry = items.find((it) => it.name === name);
			if (!entry) throw new Error(`Registry item not found: ${name}`);
			const folder = registryFolderForType(entry.rawType);
			const defaultSubdir = entry.type === "component" ? join("compositions", "components", name) : join("compositions", name);
			const destBase = resolve(pos[1] || join(process.cwd(), defaultSubdir));
			const varsObj = flags.vars ? JSON.parse(String(flags.vars)) : null;

			const written = [];
			let sourceUsed = "bundled-offline";
			if (!flags.remote) {
				const bundle = await loadOfflineRegistryBundle();
				const bundledItem = bundle?.[name];
				if (bundledItem && bundledItem.files && Object.keys(bundledItem.files).length > 0) {
					for (const [relFile, rawContent] of Object.entries(bundledItem.files)) {
						let content = String(rawContent);
						if (varsObj && typeof varsObj === "object") {
							for (const [k, v] of Object.entries(varsObj)) {
								content = content.replaceAll(`{{${k}}}`, String(v));
							}
						}
						const outPath = join(destBase, relFile);
						await mkdir(dirname(outPath), { recursive: true });
						await writeFile(outPath, content, "utf8");
						written.push(outPath);
					}
				}
			}

			if (written.length === 0) {
				sourceUsed = "github-remote";
				const apiUrl = `https://api.github.com/repos/heygen-com/hyperframes/contents/registry/${folder}/${name}`;
				const res = await fetch(apiUrl, { headers: { "User-Agent": "pi-android-pimedia" } });
				if (!res.ok) throw new Error(`GitHub API ${res.status} fetching ${apiUrl}`);
				const files = await res.json();
				for (const f of Array.isArray(files) ? files : []) {
					if (f.type !== "file" || !f.download_url) continue;
					const content = await (await fetch(f.download_url, { headers: { "User-Agent": "pi-android-pimedia" } })).text();
					const outPath = join(destBase, f.name);
					await mkdir(dirname(outPath), { recursive: true });
					await writeFile(outPath, content, "utf8");
					written.push(outPath);
				}
			}
			const entryHtml = written.find((p) => p.endsWith("/index.html")) || written.find((p) => /\.html?$/i.test(p)) || null;
			console.log(JSON.stringify({ ok: true, source: sourceUsed, name, type: entry.type, destDir: destBase, entryHtml, fileCount: written.length, files: written }, null, 2));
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
		if (sub === "frames" || sub === "image") {
			const timestampsMs = flags.times ? String(flags.times).split(",").map(Number).filter(Number.isFinite) : [];
			const out = await call("/app/media/frames", {
				source: resolveMaybeLocal(pos[0]),
				timestampsMs,
				intervalMs: flags.interval ? Number(flags.interval) : 0,
				exact: Boolean(flags.exact),
				maxWidth: flags.width ? Number(flags.width) : 720,
				outputDir: flags.out ? resolve(flags.out) : undefined,
				format: flags.format || "jpg",
				quality: flags.quality ? Number(flags.quality) : 90,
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
				columns: flags.cols || flags.columns ? Number(flags.cols || flags.columns) : undefined,
				rows: flags.rows ? Number(flags.rows) : undefined,
				framesPerSource: flags["frames-per-source"] || flags.framesPerSource ? Number(flags["frames-per-source"] || flags.framesPerSource) : undefined,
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
				inPlace: Boolean(flags["in-place"] || flags.inPlace),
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
		const atRaw = flags.at !== undefined ? Number(flags.at) : 0;
		const timeMs = Number.isFinite(atRaw) ? (atRaw > 0 && atRaw < 100 && !String(flags.at).endsWith("ms") ? Math.round(atRaw * 1000) : Math.round(atRaw)) : 0;
		const body = {
			htmlPath: target && !target.endsWith(".json") ? target : undefined,
			projectDir: target && !target.endsWith(".html") && !target.endsWith(".json") ? target : undefined,
			width: flags.width ? Number(flags.width) : undefined,
			height: flags.height ? Number(flags.height) : undefined,
			fps: flags.fps ? Number(flags.fps) : undefined,
			durationMs: flags.duration ? Number(flags.duration) : undefined,
			timeMs,
			outputPath: flags.out ? resolve(flags.out) : undefined,
			videoMime: flags.codec === "hevc" || flags.codec === "h265" ? "video/hevc" : (flags.codec === "avc" || flags.codec === "h264" ? "video/avc" : undefined),
			bitrate: flags.bitrate ? Number(flags.bitrate) : undefined,
			quality: flags.quality ? String(flags.quality) : undefined,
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
