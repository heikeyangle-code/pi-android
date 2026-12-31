#!/usr/bin/env node
/**
 * Builds the official upstream HyperFrames Studio SPA (with zero-fork MobileDock + touch
 * ergonomics + AI canvas markup + WebMCP host) AND the standalone Node 22 studio-server
 * bundle into `app/src/main/assets/studio-editor/`.
 *
 * Outputs (3 compact Brotli-11 artifacts):
 *   1. `app/src/main/assets/studio-editor/studio-app.pack.br`
 *      Packed archive of the complete official `@hyperframes/studio` SPA (`index.html`,
 *      `assets/*`, `icons/*`) built with Vite using `MobileDock.tsx` as the Dock alias.
 *   2. `app/src/main/assets/studio-editor/studio-server.bundle.mjs.br`
 *      Single standalone Node 22 ESM bundle of official `@hyperframes/studio-server` +
 *      `@hyperframes/core/compiler` + `@hyperframes/lint` + PiBridge hardware delegation.
 *   3. `app/src/main/assets/studio-editor/hyperframe.runtime.iife.js.br`
 *      Verbatim official HyperFrames composition preview runtime (`entry.ts` + `hitTestAt`).
 *
 * Usage:
 *   node tools/studio-mobile/build-studio.mjs --upstream /tmp/upstream-hyperframes
 */

import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { createRequire } from "node:module";
import { existsSync, mkdirSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { brotliCompressSync, constants as zlibConstants } from "node:zlib";

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = resolve(SCRIPT_DIR, "../..");
const OUT_DIR = join(REPO_ROOT, "app/src/main/assets/studio-editor");

function parseArgs(argv) {
	let upstream = process.env.HF_UPSTREAM_DIR || "/tmp/upstream-hyperframes";
	let skipCoreBuild = false;
	for (let i = 0; i < argv.length; i++) {
		if (argv[i] === "--upstream" && argv[i + 1]) upstream = resolve(argv[++i]);
		else if (argv[i] === "--skip-core-build") skipCoreBuild = true;
	}
	return { upstream: resolve(upstream), skipCoreBuild };
}

function sha256(buf) {
	return createHash("sha256").update(buf).digest("hex");
}

function brotli11(buf) {
	return brotliCompressSync(buf, {
		params: { [zlibConstants.BROTLI_PARAM_QUALITY]: 11 },
	});
}

function walkFiles(dir) {
	const out = [];
	for (const ent of readdirSync(dir, { withFileTypes: true })) {
		const full = join(dir, ent.name);
		if (ent.isDirectory()) out.push(...walkFiles(full));
		else if (ent.isFile()) out.push(full);
	}
	return out.sort();
}

/**
 * Simple deterministic binary pack format (zero tar/zip external dependencies in Kotlin):
 *   [4-byte uint32 BE headerLength]
 *   [UTF-8 JSON header: { version: 1, files: [{ path, offset, length }] }]
 *   [concatenated raw file bytes]
 * Entire buffer is then Brotli-11 compressed into `studio-app.pack.br`.
 */
function packDirectory(rootDir) {
	const files = walkFiles(rootDir).filter((f) => {
		const rel = relative(rootDir, f).replace(/\\/g, "/");
		// Drop unused duplicate `styles.css` (already imported as `assets/index-*.css`)
		return rel !== "styles.css";
	});
	const entries = [];
	const chunks = [];
	let offset = 0;
	for (const full of files) {
		const rel = relative(rootDir, full).replace(/\\/g, "/");
		const data = readFileSync(full);
		entries.push({ path: rel, offset, length: data.length });
		chunks.push(data);
		offset += data.length;
	}
	const headerBuf = Buffer.from(JSON.stringify({ version: 1, files: entries }), "utf8");
	const lenBuf = Buffer.alloc(4);
	lenBuf.writeUInt32BE(headerBuf.length, 0);
	return {
		packed: Buffer.concat([lenBuf, headerBuf, ...chunks]),
		fileCount: entries.length,
		rawBytes: offset,
	};
}

async function main() {
	const { upstream, skipCoreBuild } = parseArgs(process.argv.slice(2));
	if (!existsSync(join(upstream, "packages/studio/package.json"))) {
		throw new Error(`Upstream hyperframes repo not found at: ${upstream}`);
	}

	mkdirSync(OUT_DIR, { recursive: true });
	const studioDir = join(upstream, "packages/studio");
	const esbuildBin = join(upstream, "node_modules/.bin/esbuild");
	const viteBin = join(upstream, "node_modules/.bin/vite");

	if (!skipCoreBuild) {
		const fontDataGen = join(upstream, "packages/core/src/fonts/fontData.generated.ts");
		if (!existsSync(fontDataGen)) {
			console.log("[studio-mobile] Generating upstream core font data...");
			execFileSync("node", ["scripts/build-fonts.mjs"], {
				cwd: join(upstream, "packages/core"),
				stdio: "inherit",
			});
		}
	}

	// ---- 1. Build Official Studio SPA with MobileDock + mobileBootstrap (ZERO edits to upstream!) ----
	console.log("[studio-mobile] Building official @hyperframes/studio SPA with MobileDock shell...");
	const mobileOutDir = join(upstream, "packages/studio/.pi-mobile-dist");
	rmSync(mobileOutDir, { recursive: true, force: true });

	const viteConfigPath = join(studioDir, ".pi-mobile-vite.config.mts");
	const dockAbs = resolve(studioDir, "src/components/dock/Dock.tsx");
	const mobileDockAbs = resolve(SCRIPT_DIR, "MobileDock.tsx");
	const mobileBootstrapAbs = resolve(SCRIPT_DIR, "mobileBootstrap.ts");
	const mobileStubsAbs = resolve(SCRIPT_DIR, "mobileStubs.tsx");
	const studioSrcAbs = resolve(studioDir, "src");

	const studioPkg = JSON.parse(readFileSync(join(studioDir, "package.json"), "utf8"));
	const viteConfigSource = `
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
import { resolve } from "node:path";
import { TELEMETRY_OPT_OUT_DEFINE } from "./vite.telemetry";

const STUDIO_DIR = ${JSON.stringify(studioDir)};
const UPSTREAM_DOCK = ${JSON.stringify(dockAbs)};
const MOBILE_DOCK = ${JSON.stringify(mobileDockAbs)};
const MOBILE_BOOTSTRAP = ${JSON.stringify(mobileBootstrapAbs)};
const MOBILE_STUBS = ${JSON.stringify(mobileStubsAbs)};
const STUDIO_SRC = ${JSON.stringify(studioSrcAbs)};

function piMobileStudioPlugin() {
  return {
    name: "pi-android-mobile-studio",
    enforce: "pre",
    resolveId(source, importer) {
      if (source.startsWith("@hf-studio/")) {
        return resolve(STUDIO_SRC, source.slice("@hf-studio/".length));
      }
      if (importer && !importer.includes("tools/studio-mobile")) {
        if (
          source === "./dock/Dock" ||
          source === "./dock/Dock.tsx" ||
          source === "./components/dock/Dock" ||
          source === "../components/dock/Dock" ||
          source.endsWith("/components/dock/Dock") ||
          source.endsWith("/components/dock/Dock.tsx")
        ) {
          return MOBILE_DOCK;
        }
      }
      if (source === UPSTREAM_DOCK) return MOBILE_DOCK;
      if (importer && !importer.includes("tools/studio-mobile")) {
        const norm = source.replace(/\.(tsx?|jsx?)$/, "");
        if (
          norm.endsWith("/StudioFeedbackCard") ||
          norm === "./StudioFeedbackCard" ||
          norm === "./feedback/StudioFeedbackCard" ||
          norm.endsWith("/CatalogDesktopUpsell") ||
          norm === "./CatalogDesktopUpsell" ||
          norm === "../desktop-card/CatalogDesktopUpsell" ||
          norm.endsWith("/DesktopAppCard") ||
          norm === "./DesktopAppCard" ||
          norm === "./desktop-card/DesktopAppCard" ||
          norm.endsWith("/OpenInDesktopButton") ||
          norm === "./OpenInDesktopButton" ||
          norm === "../OpenInDesktopButton" ||
          norm.endsWith("/useRemoveBackground") ||
          norm === "../hooks/useRemoveBackground" ||
          norm === "./useRemoveBackground"
        ) {
          return MOBILE_STUBS;
        }
      }
      return null;
    },
    transform(code, id) {
      if (id.endsWith("/packages/studio/src/main.tsx")) {
        return {
          code: "import " + JSON.stringify(MOBILE_BOOTSTRAP) + ";\\n" + code,
          map: null,
        };
      }
      return null;
    },
  };
}

export default defineConfig({
  root: STUDIO_DIR,
  plugins: [piMobileStudioPlugin(), react(), tailwindcss()],
  define: {
    __STUDIO_VERSION__: JSON.stringify(${JSON.stringify(studioPkg.version + "-pi-android")}),
    ...TELEMETRY_OPT_OUT_DEFINE,
  },
  resolve: {
    conditions: ["browser", "module", "import", "default"],
    alias: {
      "@hf-studio": STUDIO_SRC,
      canvas: resolve(STUDIO_DIR, "src/shims/canvasBrowserStub.js"),
      "@hyperframes/player/load-limit": resolve(STUDIO_DIR, "../player/src/load-limit.ts"),
      "@hyperframes/player": resolve(STUDIO_DIR, "../player/src/hyperframes-player.ts"),
      "@hyperframes/core/runtime-script": resolve(STUDIO_DIR, "src/shims/runtimeScriptFromStudio.ts"),
      "@hyperframes/studio-server/source-mutation": resolve(
        STUDIO_DIR,
        "../studio-server/src/helpers/sourceMutation.ts",
      ),
    },
  },
  build: {
    outDir: ${JSON.stringify(mobileOutDir)},
    emptyOutDir: true,
    sourcemap: false,
    target: "es2020",
    chunkSizeWarningLimit: 6000,
    minify: false,
    cssMinify: false,
    reportCompressedSize: false,
  },
});
`;
	writeFileSync(viteConfigPath, viteConfigSource, "utf8");
	try {
		execFileSync(viteBin, ["build", "--config", viteConfigPath], {
			cwd: studioDir,
			stdio: "inherit",
			env: { ...process.env, NODE_ENV: "production", RAYON_NUM_THREADS: "1", TOKIO_WORKER_THREADS: "1", UV_THREADPOOL_SIZE: "2" },
		});
	} finally {
		rmSync(viteConfigPath, { force: true });
	}

	// Fast, single-process esbuild minification of emitted JS/CSS assets
	const assetsDir = join(mobileOutDir, "assets");
	if (existsSync(assetsDir)) {
		for (const name of readdirSync(assetsDir)) {
			const full = join(assetsDir, name);
			if (name.endsWith(".js") || name.endsWith(".css")) {
				execFileSync(esbuildBin, [full, "--minify", "--target=es2020", "--legal-comments=none", "--allow-overwrite", `--outfile=${full}`], { cwd: upstream, stdio: "inherit" });
			}
		}
	}
	const { packed, fileCount, rawBytes } = packDirectory(mobileOutDir);
	const packedBr = brotli11(packed);
	const packOut = join(OUT_DIR, "studio-app.pack.br");
	writeFileSync(packOut, packedBr);
	console.log(
		`[studio-mobile] studio-app.pack.br: ${fileCount} files | raw ${(rawBytes / 1024 / 1024).toFixed(2)} MB | brotli-11 ${(packedBr.length / 1024 / 1024).toFixed(2)} MB`,
	);
	rmSync(mobileOutDir, { recursive: true, force: true });

	// ---- 2. Bundle Official Studio Server into Standalone Node 22 ESM ----
	console.log("[studio-mobile] Bundling standalone Node 22 studio-server.bundle.mjs.br...");
	const serverTmpOut = join(upstream, ".pi-studio-server.bundle.mjs");
	const serverEntryCopy = join(upstream, ".pi-server-entry.ts");
	const inProcRunnerCopy = join(upstream, "packages/studio-server/src/helpers/.pi-inprocess-build.ts");
	writeFileSync(serverEntryCopy, readFileSync(join(SCRIPT_DIR, "serverEntry.ts"), "utf8"), "utf8");
	writeFileSync(inProcRunnerCopy, readFileSync(join(SCRIPT_DIR, "inProcessSubCompositionBuild.ts"), "utf8"), "utf8");
	const esbuildApi = createRequire(join(upstream, "package.json"))("esbuild");
	try {
		await esbuildApi.build({
			entryPoints: [serverEntryCopy],
			bundle: true,
			platform: "node",
			format: "esm",
			target: "node22",
			conditions: ["bun"],
			external: ["sharp"],
			legalComments: "none",
			minify: true,
			banner: {
				js: 'import { createRequire as __piCr } from "node:module"; const require = __piCr(import.meta.url);',
			},
			outfile: serverTmpOut,
			absWorkingDir: upstream,
			plugins: [
				{
					name: "pi-inprocess-subcomposition-build",
					setup(build) {
						build.onResolve({ filter: /subCompositionBuild(\.js|\.ts)?$/ }, () => ({
							path: inProcRunnerCopy,
						}));
					},
				},
			],
		});
		const serverRaw = readFileSync(serverTmpOut);
		const serverBr = brotli11(serverRaw);
		writeFileSync(join(OUT_DIR, "studio-server.bundle.mjs.br"), serverBr);
		console.log(
			`[studio-mobile] studio-server.bundle.mjs.br: raw ${(serverRaw.length / 1024 / 1024).toFixed(2)} MB | brotli-11 ${(serverBr.length / 1024 / 1024).toFixed(2)} MB`,
		);
	} finally {
		rmSync(serverEntryCopy, { force: true });
		rmSync(inProcRunnerCopy, { force: true });
		rmSync(serverTmpOut, { force: true });
	}

	// ---- 3. Bundle Official HyperFrames Preview Runtime (entry.ts + hitTestAt) ----
	console.log("[studio-mobile] Bundling hyperframe.runtime.iife.js.br...");
	const rtEntry = join(upstream, ".pi-runtime-entry.ts");
	const rtTmpOut = join(upstream, ".pi-hyperframe.runtime.iife.js");
	writeFileSync(
		rtEntry,
		[
			`import ${JSON.stringify(join(upstream, "packages/core/src/runtime/entry.ts"))};`,
			`import { hitTestAt } from ${JSON.stringify(join(upstream, "packages/core/src/runtime/hitTest.ts"))};`,
			`(globalThis as any).__hfHitTestAt = hitTestAt;`,
		].join("\n"),
		"utf8",
	);
	try {
		execFileSync(
			esbuildBin,
			[
				rtEntry,
				"--bundle",
				"--minify",
				"--format=iife",
      "--conditions=bun",
				"--platform=browser",
				"--target=es2020",
				"--legal-comments=none",
				"--define:console=globalThis.console",
				`--outfile=${rtTmpOut}`,
			],
			{ cwd: upstream, stdio: "inherit" },
		);
		const rtRaw = readFileSync(rtTmpOut);
		const rtBr = brotli11(rtRaw);
		writeFileSync(join(OUT_DIR, "hyperframe.runtime.iife.js.br"), rtBr);
		console.log(
			`[studio-mobile] hyperframe.runtime.iife.js.br: raw ${(rtRaw.length / 1024).toFixed(1)} KB | brotli-11 ${(rtBr.length / 1024).toFixed(1)} KB`,
		);
	} finally {
		rmSync(rtEntry, { force: true });
		rmSync(rtTmpOut, { force: true });
	}

	// ---- 4. Write deterministic manifest stamp for Android lazy extraction cache ----
	const manifest = {
		version: "0.10.84-pi-android",
		appPackSha256: sha256(readFileSync(packOut)).slice(0, 16),
		serverSha256: sha256(readFileSync(join(OUT_DIR, "studio-server.bundle.mjs.br"))).slice(0, 16),
		runtimeSha256: sha256(readFileSync(join(OUT_DIR, "hyperframe.runtime.iife.js.br"))).slice(0, 16),
	};
	writeFileSync(join(OUT_DIR, "studio-manifest.json"), JSON.stringify(manifest, null, 2) + "\n", "utf8");
	console.log("[studio-mobile] Manifest:", JSON.stringify(manifest));
}

main();
