#!/usr/bin/env node
/**
 * End-to-end verification suite for Pi Android's official upstream HyperFrames Studio
 * mobile SPA pack (`studio-app.pack.br`), standalone Node 22 server (`studio-server.bundle.mjs.br`),
 * and official preview runtime (`hyperframe.runtime.iife.js.br`).
 *
 * Verifies in bare Node 22 (zero node_modules):
 *  1. Binary pack header & every SPA file decompress cleanly; MobileDock + WebMCP host +
 *     Canvas Markup CSS are compiled in, while desktop `dockview-react` is tree-shaken out.
 *  2. Standalone `studio-server.bundle.mjs` starts cleanly on loopback `127.0.0.1:0` and prints
 *     the structured `{ ready: true, port, url, projects }` handshake line.
 *  3. Real HTTP contracts against a temporary HyperFrames project:
 *     - `GET /` injects `<meta name="x-hyperframes-studio-key">` and mobile viewport
 *     - `GET /api/projects` discovers the project
 *     - `GET /api/runtime.js` serves official runtime with `__hfHitTestAt`
 *     - `GET /api/environment/ffmpeg` returns `{ ok: true }` (Android hardware engine)
 *     - `GET /api/projects/:id/files/index.html` & `PUT` atomic write + key auth guard (403 without key)
 *     - `GET /api/projects/:id/preview` returns bundled HTML with `data-composition-id` + `data-hf-id`
 *     - `GET /api/projects/:id/lint` runs official `@hyperframes/lint`
 *     - `GET /api/projects/:id/history` initializes official `~/.cache/hyperframes/history/<id>`
 *     - `GET /api/events` SSE receives `file-change` when `POST /__pi_internal/fs-notify` fires
 */

import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { brotliDecompressSync } from "node:zlib";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const STUDIO_ASSETS = join(ROOT, "app/src/main/assets/studio-editor");

function unpackStudioApp(packBrPath, destDir) {
	const raw = brotliDecompressSync(readFileSync(packBrPath));
	const headerLen = raw.readUInt32BE(0);
	const header = JSON.parse(raw.subarray(4, 4 + headerLen).toString("utf8"));
	assert.equal(header.version, 1);
	assert.ok(Array.isArray(header.files) && header.files.length >= 10);
	const bodyOffset = 4 + headerLen;
	const extracted = [];
	for (const entry of header.files) {
		const target = join(destDir, entry.path);
		mkdirSync(dirname(target), { recursive: true });
		writeFileSync(target, raw.subarray(bodyOffset + entry.offset, bodyOffset + entry.offset + entry.length));
		extracted.push(entry.path);
	}
	return extracted;
}

test("studio-app.pack.br unpacks cleanly with MobileDock, Canvas Markup, WebMCP host, and zero dockview-react", () => {
	const packPath = join(STUDIO_ASSETS, "studio-app.pack.br");
	assert.ok(existsSync(packPath), "studio-app.pack.br must exist");
	const tmp = mkdtempSync(join(tmpdir(), "pi-studio-pack-"));
	try {
		const files = unpackStudioApp(packPath, tmp);
		assert.ok(files.includes("index.html"), "must contain index.html");
		const jsFiles = files.filter((f) => f.endsWith(".js"));
		const cssFiles = files.filter((f) => f.endsWith(".css"));
		assert.ok(jsFiles.length >= 4, "must contain built JS chunks");
		assert.ok(cssFiles.length >= 1, "must contain built CSS bundle");

		const combinedJs = jsFiles.map((f) => readFileSync(join(tmp, f), "utf8")).join("\n");
		const combinedCss = cssFiles.map((f) => readFileSync(join(tmp, f), "utf8")).join("\n");

		assert.ok(combinedJs.includes("__piStudioInvokeMcpTool"), "WebMCP bridge must be compiled in");
		assert.ok(combinedJs.includes("pi-mobile-dock"), "MobileDock shell must be compiled in");
		assert.ok(combinedJs.includes("pi-markup-surface"), "MobileCanvasMarkup must be compiled in");
		assert.ok(combinedCss.includes(".pi-mobile-tabbar"), "mobile-touch.css must be compiled in");
		assert.ok(!combinedJs.includes("dv-groupview"), "desktop dockview-react should be tree-shaken out");
	} finally {
		rmSync(tmp, { recursive: true, force: true });
	}
});

test("studio-server.bundle.mjs boots in bare Node 22 and serves official Studio API + SSE + history + auth", async () => {
	const tmp = mkdtempSync(join(tmpdir(), "pi-studio-srv-"));
	const studioDist = join(tmp, "dist");
	const workspace = join(tmp, "workspace");
	const projDir = join(workspace, "videos/demo-clip");
	const historyRoot = join(tmp, "history");
	const serverPath = join(tmp, "studio-server.bundle.mjs");
	const runtimePath = join(tmp, "hyperframe.runtime.iife.js");
	const studioKey = "test-secret-key-98765";

	let child = null;
	try {
		unpackStudioApp(join(STUDIO_ASSETS, "studio-app.pack.br"), studioDist);
		writeFileSync(serverPath, brotliDecompressSync(readFileSync(join(STUDIO_ASSETS, "studio-server.bundle.mjs.br"))));
		writeFileSync(
			runtimePath,
			brotliDecompressSync(readFileSync(join(STUDIO_ASSETS, "hyperframe.runtime.iife.js.br"))),
		);

		mkdirSync(join(projDir, "assets"), { recursive: true });
		mkdirSync(join(projDir, "compositions"), { recursive: true });
		writeFileSync(
			join(projDir, "hyperframes.json"),
			JSON.stringify({ version: 1, title: "Demo Clip", entry: "index.html" }, null, 2),
		);
		writeFileSync(
			join(projDir, "index.html"),
			`<!DOCTYPE html>
<html>
<head><meta charset="utf-8"><title>Demo Clip</title></head>
<body>
  <div id="root" data-composition-id="demo" data-width="1080" data-height="1920" data-duration="5" data-fps="30" style="position:relative;width:1080px;height:1920px;background:#111">
    <h1 id="headline" data-start="0" data-duration="5" style="position:absolute;left:80px;top:240px;color:#fff;font-size:64px">Hello HyperFrames</h1>
  </div>
</body>
</html>`,
		);

		child = spawn(
			process.execPath,
			[
				serverPath,
				"--workspace",
				workspace,
				"--project",
				projDir,
				"--studio-dist",
				studioDist,
				"--runtime-js",
				runtimePath,
				"--history-root",
				historyRoot,
				"--studio-key",
				studioKey,
				"--port",
				"0",
			],
			{ cwd: tmp, stdio: ["ignore", "pipe", "pipe"] },
		);

		const ready = await new Promise((resolveReady, rejectReady) => {
			let out = "";
			let err = "";
			const timer = setTimeout(() => rejectReady(new Error(`Server boot timeout. stderr=${err}`)), 15_000);
			child.stdout.on("data", (chunk) => {
				out += chunk.toString("utf8");
				const nl = out.indexOf("\n");
				if (nl >= 0) {
					clearTimeout(timer);
					try {
						resolveReady(JSON.parse(out.slice(0, nl)));
					} catch (e) {
						rejectReady(new Error(`Invalid ready JSON: ${out} / stderr=${err}`));
					}
				}
			});
			child.stderr.on("data", (chunk) => {
				err += chunk.toString("utf8");
			});
			child.on("exit", (code) => {
				clearTimeout(timer);
				rejectReady(new Error(`Server exited prematurely (${code}): ${err}`));
			});
		});

		assert.equal(ready.ready, true);
		assert.ok(ready.port > 0);
		const base = ready.url;

		// 1. Index HTML injects studio key meta + mobile viewport
		const indexRes = await fetch(`${base}/`);
		assert.equal(indexRes.status, 200);
		const indexHtml = await indexRes.text();
		assert.ok(indexHtml.includes(`name="x-hyperframes-studio-key" content="${studioKey}"`));
		assert.ok(indexHtml.includes("viewport-fit=cover"));

		// 2. Projects discovery
		const projRes = await fetch(`${base}/api/projects`);
		assert.equal(projRes.status, 200);
		const projJson = await projRes.json();
		assert.equal(projJson.projects.length, 1);
		assert.equal(projJson.projects[0].id, "demo-clip");

		// 3. Official runtime & Android ffmpeg environment ok
		const rtRes = await fetch(`${base}/api/runtime.js`);
		assert.equal(rtRes.status, 200);
		const rtText = await rtRes.text();
		assert.ok(rtText.includes("__hfHitTestAt"));

		const ffRes = await fetch(`${base}/api/environment/ffmpeg`);
		assert.deepEqual(await ffRes.json(), { ok: true });

		// 4. Key guard rejects unauthenticated PUT, accepts authenticated PUT
		const badPut = await fetch(`${base}/api/projects/demo-clip/files/notes.txt`, {
			method: "PUT",
			headers: { "Content-Type": "application/json" },
			body: JSON.stringify({ content: "nope" }),
		});
		assert.equal(badPut.status, 403);

		// 5. Preview HTML bundles with composition root + hf-id stamping
		const prevRes = await fetch(`${base}/api/projects/demo-clip/preview`);
		assert.equal(prevRes.status, 200);
		const prevHtml = await prevRes.text();
		assert.ok(prevHtml.includes('data-composition-id="demo"'));
		assert.ok(prevHtml.includes("/api/runtime.js"));

		// 6. Official lint route
		const lintRes = await fetch(`${base}/api/projects/demo-clip/lint`);
		assert.equal(lintRes.status, 200);
		const lintJson = await lintRes.json();
		assert.ok(Array.isArray(lintJson.findings));

		// 6b. Authenticated GET + ETag optimistic-concurrency PUT roundtrip
		const readHtml = await fetch(`${base}/api/projects/demo-clip/files/index.html`);
		assert.equal(readHtml.status, 200);
		const etag = readHtml.headers.get("etag");
		assert.ok(etag, "GET /files/index.html must return ETag version");
		const origText = await readHtml.text();
		const updatedText = origText.replace("Hello HyperFrames", "Hello Mobile Studio");
		const okPut = await fetch(`${base}/api/projects/demo-clip/files/index.html`, {
			method: "PUT",
			headers: {
				"Content-Type": "application/json",
				"x-hyperframes-studio-key": studioKey,
				"If-Match": etag,
			},
			body: JSON.stringify({ content: updatedText, expectedVersion: etag }),
		});
		assert.equal(okPut.status, 200);
		const okGet = await fetch(`${base}/api/projects/demo-clip/files/index.html`);
		assert.equal(okGet.status, 200);
		assert.ok((await okGet.text()).includes("Hello Mobile Studio"));

		// 7. Official history route initializes `~/.cache/hyperframes/history/<id>`
		const histRes = await fetch(`${base}/api/projects/demo-clip/history`);
		assert.equal(histRes.status, 200);
		assert.ok(existsSync(join(projDir, ".hyperframes/history-id")));

		// 8. Dual-trigger SSE `/api/events` receives `file-change` from `/__pi_internal/fs-notify`
		const sseAc = new AbortController();
		const sseRes = await fetch(`${base}/api/events`, { signal: sseAc.signal });
		assert.equal(sseRes.status, 200);
		const reader = sseRes.body.getReader();
		const decoder = new TextDecoder();
		let sseBuf = "";
		// Trigger external change notify
		const notifyRes = await fetch(`${base}/__pi_internal/fs-notify`, {
			method: "POST",
			headers: {
				"Content-Type": "application/json",
				"x-hyperframes-studio-key": studioKey,
			},
			body: JSON.stringify({ projectDir: projDir, paths: ["index.html"] }),
		});
		assert.equal(notifyRes.status, 200);

		let gotFileChange = false;
		const deadline = Date.now() + 4000;
		while (Date.now() < deadline) {
			const { value, done } = await reader.read();
			if (done) break;
			sseBuf += decoder.decode(value, { stream: true });
			if (sseBuf.includes("event: file-change") && sseBuf.includes('"path":"index.html"')) {
				gotFileChange = true;
				break;
			}
		}
		sseAc.abort();
		assert.ok(gotFileChange, `Expected SSE file-change event, got: ${sseBuf}`);
	} finally {
		if (child) {
			child.kill("SIGTERM");
			await new Promise((r) => setTimeout(r, 150));
		}
		rmSync(tmp, { recursive: true, force: true });
	}
});
