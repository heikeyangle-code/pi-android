import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import http from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { brotliDecompressSync } from "node:zlib";

const REPO_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const STUDIO_ASSETS = join(REPO_ROOT, "app/src/main/assets/studio-editor");

function unpackStudioApp(packBrPath, destDir) {
	const raw = brotliDecompressSync(readFileSync(packBrPath));
	const headerLen = raw.readUInt32BE(0);
	const header = JSON.parse(raw.subarray(4, 4 + headerLen).toString("utf8"));
	const payloadStart = 4 + headerLen;
	const extracted = [];
	for (const f of header.files) {
		const out = join(destDir, f.path);
		mkdirSync(dirname(out), { recursive: true });
		writeFileSync(out, raw.subarray(payloadStart + f.offset, payloadStart + f.offset + f.length));
		extracted.push(f.path);
	}
	return extracted;
}

// Minimal valid 1x1 PNG bytes for mock PiBridge thumbnail / freeze-frame
const TINY_PNG_B64 =
	"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=";
// Minimal 4-sample float32le PCM (16 bytes)
const TINY_PCM_B64 = Buffer.from(new Float32Array([0.0, 0.25, -0.25, 0.5]).buffer).toString("base64");
// Minimal mock TTF header bytes
const TINY_FONT_B64 = Buffer.from([0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x10]).toString("base64");

test("studio-app.pack.br unpacks cleanly with MobileDock, Canvas Markup, WebMCP host, i18n, and zero desktop bloat", () => {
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
		assert.ok(combinedJs.includes("__piStudioHandleBack"), "Hierarchical back handler must be compiled in");
		assert.ok(combinedJs.includes("__piSetStudioWindowMode"), "Floating/Minimized mode bridge must be compiled in");
		assert.ok(combinedJs.includes("pi-mobile-dock"), "MobileDock shell must be compiled in");
		assert.ok(combinedJs.includes("pi-markup-surface"), "MobileCanvasMarkup must be compiled in");
		assert.ok(combinedCss.includes(".pi-mobile-tabbar"), "mobile-touch.css must be compiled in");
		assert.ok(combinedCss.includes("is-compact-pip"), "compact PiP CSS rules must be compiled in");
		assert.ok(!combinedJs.includes("dv-groupview"), "desktop dockview-react should be tree-shaken out");
		assert.ok(
			!combinedJs.includes("Studio crashed. What were you doing?"),
			"HeyGen crash telemetry card must be stripped",
		);
		assert.ok(
			!combinedJs.includes("Download HyperFrames Desktop"),
			"Desktop upsell card must be stripped",
		);
	} finally {
		rmSync(tmp, { recursive: true, force: true });
	}
});

test("studio-server.bundle.mjs boots in bare Node 22 and serves official Studio API + 5 Android hardware routes + SSE + auth", async () => {
	const tmp = mkdtempSync(join(tmpdir(), "pi-studio-srv-"));
	const studioDist = join(tmp, "dist");
	const workspace = join(tmp, "workspace");
	const projDir = join(workspace, "videos/demo-clip");
	const historyRoot = join(tmp, "history");
	const serverPath = join(tmp, "studio-server.bundle.mjs");
	const runtimePath = join(tmp, "hyperframe.runtime.iife.js");
	const studioKey = "test-secret-key-98765";
	const bridgeToken = "bridge-secret-token";
	let child = null;

	// Mock Android PiBridge HTTP server recording all bridge calls
	const bridgeCalls = [];
	const mockBridge = http.createServer((req, res) => {
		const chunks = [];
		req.on("data", (c) => chunks.push(c));
		req.on("end", () => {
			let body = {};
			try {
				body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
			} catch {}
			bridgeCalls.push({ url: req.url, body });

			const send = (data) => {
				res.writeHead(200, { "Content-Type": "application/json" });
				res.end(JSON.stringify({ ok: true, data }));
			};

			if (req.url === "/app/studio/editor/thumbnail") {
				return send({ mime: "image/png", width: 1080, height: 1920, base64: TINY_PNG_B64 });
			}
			if (req.url === "/app/studio/editor/audio_loudness") {
				return send({ integratedLufs: -18.4, truePeakDbfs: -1.8, samplePeakDbfs: -2.0, durationMs: 5000 });
			}
			if (req.url === "/app/studio/editor/audio_pcm") {
				return send({ sampleRate: body.rate || 48000, channels: body.channels === "all" ? 2 : 1, base64: TINY_PCM_B64 });
			}
			if (req.url === "/app/studio/editor/fonts") {
				if (body.action === "file") {
					return send({ family: body.family, format: "ttf", base64: TINY_FONT_B64 });
				}
				return send({ fonts: ["PiTestSans", "Roboto"], count: 2 });
			}
			if (req.url === "/app/studio/editor/export_progress") {
				return send({ ok: true });
			}
			if (req.url === "/app/studio/render") {
				if (body.outputPath) {
					mkdirSync(dirname(body.outputPath), { recursive: true });
					writeFileSync(body.outputPath, Buffer.from("ftypmp42mock"));
				}
				return send({ outputPath: body.outputPath, ok: true });
			}
			res.writeHead(404, { "Content-Type": "application/json" });
			res.end(JSON.stringify({ ok: false, error: `Unknown mock endpoint ${req.url}` }));
		});
	});

	await new Promise((r) => mockBridge.listen(0, "127.0.0.1", r));
	const bridgeAddr = mockBridge.address();
	const bridgeUrl = `http://127.0.0.1:${bridgeAddr.port}`;

	try {
		unpackStudioApp(join(STUDIO_ASSETS, "studio-app.pack.br"), studioDist);
		writeFileSync(serverPath, brotliDecompressSync(readFileSync(join(STUDIO_ASSETS, "studio-server.bundle.mjs.br"))));
		writeFileSync(
			runtimePath,
			brotliDecompressSync(readFileSync(join(STUDIO_ASSETS, "hyperframe.runtime.iife.js.br"))),
		);

		mkdirSync(join(projDir, "assets"), { recursive: true });
		mkdirSync(join(projDir, "compositions"), { recursive: true });
		// Ignored directories that must NOT show up as projects
		mkdirSync(join(workspace, "renders/fake-proj"), { recursive: true });
		writeFileSync(join(workspace, "renders/fake-proj/index.html"), "<html></html>");
		mkdirSync(join(workspace, "work-1234-abcdef"), { recursive: true });
		writeFileSync(join(workspace, "work-1234-abcdef/index.html"), "<html></html>");
		// Global assets manifest in workspace
		mkdirSync(join(workspace, ".media"), { recursive: true });
		writeFileSync(
			join(workspace, ".media/manifest.jsonl"),
			JSON.stringify({
				id: "asset-global-1",
				reusable: true,
				type: "video",
				sha: "sha-demo-1",
				description: "Demo clip",
				entity: "demo",
			}) + "\n",
		);
		// Dummy media clip in project
		writeFileSync(join(projDir, "assets/clip.mp4"), Buffer.from("00000018ftypmp42mockvideo"));
		writeFileSync(
			join(projDir, "hyperframes.json"),
			JSON.stringify({ version: 1, title: "Demo Clip", entry: "index.html" }, null, 2),
		);
		writeFileSync(
			join(projDir, "index.html"),
			`<!DOCTYPE html><html><head><meta charset="utf-8"><title>Demo Clip</title></head><body>
  <div id="root" data-composition-id="demo" data-width="1080" data-height="1920" data-duration="5" data-fps="30" style="position:relative;width:1080px;height:1920px;background:#111">
    <video id="hero-clip" src="assets/clip.mp4" data-start="0" data-duration="5" style="position:absolute;left:0;top:0;width:1080px;height:1920px"></video>
    <h1 id="headline" data-start="0" data-duration="5" style="position:absolute;left:80px;top:240px;color:#fff;font-size:64px">Hello HyperFrames</h1>
  </div>
</body></html>`,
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
				"--bridge-url",
				bridgeUrl,
				"--bridge-token",
				bridgeToken,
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
					} catch {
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

		// 2. Projects discovery (ignores renders/ and work-*-* temp dirs)
		const projRes = await fetch(`${base}/api/projects`);
		assert.equal(projRes.status, 200);
		const projJson = await projRes.json();
		assert.equal(projJson.projects.length, 1);
		assert.equal(projJson.projects[0].id, "demo-clip");

		// 3. Official runtime & honest Android ffmpeg environment check
		const rtRes = await fetch(`${base}/api/runtime.js`);
		assert.equal(rtRes.status, 200);
		const rtText = await rtRes.text();
		assert.ok(rtText.includes("__hfHitTestAt"));

		const ffRes = await fetch(`${base}/api/environment/ffmpeg`);
		const ffJson = await ffRes.json();
		assert.equal(ffJson.ok, true);
		assert.equal(ffJson.engine, "android-hardware");
		assert.equal(typeof ffJson.localFfmpeg, "boolean");

		// 4. Key guard rejects unauthenticated PUT, accepts authenticated PUT
		const badPut = await fetch(`${base}/api/projects/demo-clip/files/notes.txt`, {
			method: "PUT",
			headers: { "Content-Type": "application/json" },
			body: JSON.stringify({ content: "nope" }),
		});
		assert.equal(badPut.status, 403);

		// 5. Preview HTML bundles with composition root + runtime
		const prevRes = await fetch(`${base}/api/projects/demo-clip/preview`);
		assert.equal(prevRes.status, 200);
		const prevHtml = await prevRes.text();
		assert.ok(prevHtml.includes('data-composition-id="demo"'));
		assert.ok(prevHtml.includes("/api/runtime.js"));

		// 6. Official lint + ETag PUT + history
		const lintRes = await fetch(`${base}/api/projects/demo-clip/lint`);
		assert.equal(lintRes.status, 200);
		assert.ok(Array.isArray((await lintRes.json()).findings));

		const readHtml = await fetch(`${base}/api/projects/demo-clip/files/index.html`);
		const etag = readHtml.headers.get("etag");
		assert.ok(etag, "GET /files/index.html must return ETag version");
		const origJson = await readHtml.json();
		const okPut = await fetch(`${base}/api/projects/demo-clip/files/index.html`, {
			method: "PUT",
			headers: {
				"Content-Type": "text/plain",
				"x-hyperframes-studio-key": studioKey,
				"If-Match": etag,
			},
			body: origJson.content.replace("Hello HyperFrames", "Hello Mobile Studio"),
		});
		assert.equal(okPut.status, 200);
		const histRes = await fetch(`${base}/api/projects/demo-clip/history`);
		assert.equal(histRes.status, 200);
		assert.ok(existsSync(join(projDir, ".hyperframes/history-id")));

		// 7. Native Android-bridged 5 backend routes + Global Assets
		// 7a. Android system fonts list & file
		const fontsRes = await fetch(`${base}/api/fonts`);
		assert.equal(fontsRes.status, 200);
		const fontsJson = await fontsRes.json();
		assert.ok(Array.isArray(fontsJson.fonts) && fontsJson.fonts.includes("PiTestSans"), "Android fonts must be merged");

		const fontFileRes = await fetch(`${base}/api/fonts/file?family=PiTestSans`);
		assert.equal(fontFileRes.status, 200);
		assert.equal(fontFileRes.headers.get("content-type"), "font/ttf");
		assert.equal((await fontFileRes.arrayBuffer()).byteLength, 8);

		// 7b. Audio PCM decode via Android MediaCodec bridge
		const pcmRes = await fetch(`${base}/api/projects/demo-clip/pcm/assets/clip.mp4?rate=48000`);
		assert.equal(pcmRes.status, 200);
		assert.equal(pcmRes.headers.get("x-sample-rate"), "48000");
		assert.equal(pcmRes.headers.get("x-channels"), "1");
		assert.equal((await pcmRes.arrayBuffer()).byteLength, 16);

		// 7c. Loudness normalize via Android MediaAnalyzerEngine bridge
		const loudRes = await fetch(`${base}/api/projects/demo-clip/loudness/normalize`, {
			method: "POST",
			headers: { "Content-Type": "application/json", "x-hyperframes-studio-key": studioKey },
			body: JSON.stringify({
				id: "hero-clip",
				src: "assets/clip.mp4",
				mediaStart: 0,
				duration: 5,
				playbackRate: 1,
				volume: 1,
				targetLufs: -14,
			}),
		});
		assert.equal(loudRes.status, 200, `Loudness normalize failed: ${loudRes.status} ${await loudRes.clone().text()}`);
		const loudJson = await loudRes.json();
		assert.ok(bridgeCalls.some((c) => c.url === "/app/studio/editor/audio_loudness"), "Must invoke Android loudness bridge");
		assert.ok(loudJson.plan && typeof loudJson.plan === "object");

		// 7d. Freeze-frame via Android exact full-res PNG bridge
		const latestHtml = await fetch(`${base}/api/projects/demo-clip/files/index.html`);
		const latestEtag = latestHtml.headers.get("etag");
		const freezeRes = await fetch(`${base}/api/projects/demo-clip/file-mutations/freeze-frame`, {
			method: "POST",
			headers: { "Content-Type": "application/json", "x-hyperframes-studio-key": studioKey },
			body: JSON.stringify({
				path: "index.html",
				expectedVersion: latestEtag,
				target: { id: "hero-clip", selector: "#hero-clip" },
				playhead: 1.25,
			}),
		});
		assert.equal(freezeRes.status, 200, `Freeze-frame failed: ${freezeRes.status} ${await freezeRes.clone().text()}`);
		assert.ok(
			bridgeCalls.some(
				(c) =>
					c.url === "/app/studio/editor/thumbnail" &&
					c.body?.format === "png" &&
					c.body?.exact === true &&
					c.body?.fullRes === true,
			),
			`Freeze-frame must invoke Android exact PNG thumbnail bridge (status=${freezeRes.status})`,
		);

		// 7d-2. Proxy passthrough (no 500/422 crash on ?hf-proxy=h264)
		const proxyRes = await fetch(`${base}/api/projects/demo-clip/preview/assets/clip.mp4?hf-proxy=h264`, { headers: { "Sec-Fetch-Site": "same-origin" } });
		assert.equal(proxyRes.status, 200);

		// 7e. Global assets merges workspace .media/manifest.jsonl
		const globalAssetsRes = await fetch(`${base}/api/assets/global`);
		assert.equal(globalAssetsRes.status, 200);
		const globalAssetsJson = await globalAssetsRes.json();
		assert.ok(
			JSON.stringify(globalAssetsJson).includes("asset-global-1"),
			"Workspace .media/manifest.jsonl must be surfaced in /api/assets/global",
		);

		// 8. Dual-trigger SSE `/api/events` receives `file-change` from `/__pi_internal/fs-notify`
		const sseAc = new AbortController();
		const sseRes = await fetch(`${base}/api/events`, { signal: sseAc.signal });
		assert.equal(sseRes.status, 200);
		const reader = sseRes.body.getReader();
		const decoder = new TextDecoder();
		let sseBuf = "";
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
		await new Promise((r) => mockBridge.close(r));
		rmSync(tmp, { recursive: true, force: true });
	}
});
