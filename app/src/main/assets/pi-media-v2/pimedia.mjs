#!/usr/bin/env node
/**
 * pimedia — Zero-dependency dual-system (PRoot Ubuntu + native Termux) CLI
 * for the Pi Android native MediaStore, HyperFrames hardware renderer, and
 * official 456-component HyperFrames registry index.
 */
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
	const res = await fetch(`http://127.0.0.1:${cfg.port}${endpoint}`, {
		method: "POST",
		headers: {
			"Content-Type": "application/json",
			Authorization: `Bearer ${cfg.token}`,
		},
		body: JSON.stringify(body),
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

async function loadRegistryIndex() {
	const cfg = await loadBridgeConfig().catch(() => null);
	const skillDirs = Array.isArray(cfg?.skillPaths) ? cfg.skillPaths : [];
	const candidates = [
		...skillDirs.map((d) => join(d, "hyperframes", "registry.json")),
		join(homedir(), ".pi", "agent", ".builtin-skills", "hyperframes", "registry.json"),
		"/root/.pi/agent/.builtin-skills/hyperframes/registry.json",
	];
	for (const p of candidates) {
		try {
			return JSON.parse(await readFile(p, "utf8"));
		} catch {
			// next candidate
		}
	}
	throw new Error("Bundled hyperframes registry.json not found.");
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

	// Official HyperFrames skill aliases: `pimedia catalog ...`, `pimedia add ...`, `pimedia check ...`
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
			const out = await call("/app/media/find", {
				type: flags.type || "all",
				query: flags.query,
				album: flags.album,
				limit: flags.limit ? Number(flags.limit) : 40,
				offset: flags.offset ? Number(flags.offset) : 0,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "probe" || sub === "inspect") {
			console.log(JSON.stringify(await call("/app/media/probe", { source: resolveMaybeLocal(pos[0]) }), null, 2));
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
		if (sub === "contact_sheet") {
			const out = await call("/app/media/contact_sheet", {
				source: resolveMaybeLocal(pos[0]),
				count: flags.count ? Number(flags.count) : 9,
				columns: flags.columns ? Number(flags.columns) : 3,
				cellWidth: flags.width ? Number(flags.width) : 360,
				outputPath: flags.out ? resolve(flags.out) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "image") {
			const out = await call("/app/media/image", {
				source: resolveMaybeLocal(pos[0]),
				width: flags.width ? Number(flags.width) : undefined,
				height: flags.height ? Number(flags.height) : undefined,
				rotate: flags.rotate ? Number(flags.rotate) : undefined,
				format: flags.format || "jpg",
				quality: flags.quality ? Number(flags.quality) : 90,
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

	if (group === "render") {
		const project = resolveMaybeLocal(pos[0]);
		const body = {
			project,
			width: flags.width ? Number(flags.width) : undefined,
			height: flags.height ? Number(flags.height) : undefined,
			fps: flags.fps ? Number(flags.fps) : undefined,
			durationMs: flags.duration ? Number(flags.duration) : undefined,
			timeMs: flags.at ? Number(flags.at) : 0,
			outputPath: flags.out ? resolve(flags.out) : undefined,
			codec: flags.codec,
			bitrate: flags.bitrate ? Number(flags.bitrate) : undefined,
			format: flags.format,
			verifyFrames: flags.verify !== undefined ? Number(flags.verify) : undefined,
			saveToGallery: Boolean(flags.save),
			album: flags.album,
		};
		if (sub === "check") {
			console.log(JSON.stringify(await call("/app/render/check", body), null, 2));
			return;
		}
		if (sub === "still" || sub === "preview" || sub === "video") {
			const started = await call(`/app/render/${sub}`, body);
			const done = await waitJob(started.jobId);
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
