#!/usr/bin/env node
/**
 * pimedia — Zero-dependency dual-system (PRoot Ubuntu + native Termux) CLI
 * for the Pi Android native MediaStore & HyperFrames hardware render bridge.
 *
 * Usage:
 *   pimedia health
 *   pimedia media find [--type video|image|audio|all] [--query <q>] [--album <a>] [--limit <n>]
 *   pimedia media probe <source>
 *   pimedia media frames <source> [--interval <ms>] [--times 0,1000,2000] [--exact] [--out <dir>]
 *   pimedia media image <source> [--width <px>] [--height <px>] [--rotate <deg>] [--format jpg|png|webp] [-o <path>]
 *   pimedia media import <uri> [-o <destPath>]
 *   pimedia media save <path> [--name <displayName>] [--album <album>]
 *   pimedia render check <projectOrHtml>
 *   pimedia render still <projectOrHtml> [--at <ms>] [-o <path>]
 *   pimedia render preview <projectOrHtml> [-o <path>] [--verify <n>]
 *   pimedia render video <projectOrHtml> [-o <path>] [--codec h264|hevc] [--bitrate <bps>] [--save]
 */
import { readFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join, resolve } from "node:path";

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
	const [group, sub, ...rest] = process.argv.slice(2);
	if (!group || group === "-h" || group === "--help") {
		console.log(
			[
				"pimedia — Pi Android native media & HyperFrames CLI",
				"  pimedia health",
				"  pimedia media <find|probe|frames|image|import|save> [args...]",
				"  pimedia render <check|still|preview|video> <projectOrHtml> [args...]",
			].join("\n"),
		);
		return;
	}

	if (group === "health") {
		console.log(JSON.stringify(await call("/app/health"), null, 2));
		return;
	}

	const { pos, flags } = parseFlags(rest);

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
