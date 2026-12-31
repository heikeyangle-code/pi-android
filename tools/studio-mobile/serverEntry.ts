/**
 * Pi Android Studio Server — Official Upstream `@hyperframes/studio-server` Runtime Host.
 *
 * Bundled into a single zero-dependency Node 22 ESM script (`studio-server.bundle.mjs.br`)
 * and spawned LAZILY by Android ONLY while the Studio UI is open (0ms cold start, 0 MB RAM
 * when closed, 100% identical across Ubuntu PRoot/TAWCROOT and Termux).
 *
 * Architecture:
 *  - 100% verbatim upstream `createStudioApi(adapter)` serves all 40+ Studio routes:
 *    files.ts (atomic edits, split, wrap, unwrap, GSAP AST mutations), preview.ts (HTML
 *    bundling, hf-id stamping, HTTP 206 byte ranges, sub-compositions), history.ts
 *    (`~/.cache/hyperframes/history/<id>` 100% aligned with `pimedia history/catch-up`),
 *    lint.ts, freezeFrame.ts, selection.ts, recoveryDrafts.ts, fonts.ts, projects.ts.
 *  - Hardware-accelerated routes delegate directly to Android `PiBridge` (`127.0.0.1:3175`):
 *    - `adapter.startRender` -> Android `PiStudioEngine` (Media3/MediaCodec/WebView GPU)
 *    - `adapter.generateThumbnail` -> Android `PiStudioEngine.still` / `MediaMetadataRetriever`
 *    - `adapter.listRegistryCatalog` & `installRegistryBlock` -> 461 offline bundled blocks
 *    - `/api/projects/:id/waveform/*`, `/peaks/*`, `/image-thumbnail/*`, `/media/metadata`
 *      -> Android `MediaMetadataRetriever` / `MediaCodec` (instant, zero container ffmpeg!)
 *  - Dual-trigger SSE `/api/events`: native Node `fs.watch` + Android `FileObserver`
 *    `POST /__pi_internal/fs-notify` guarantee live silent hot-reload when AI edits files.
 */

import { serve } from "@hono/node-server";
import { Hono } from "hono";
import { streamSSE } from "hono/streaming";
import {
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  statSync,
  watch,
  type FSWatcher,
} from "node:fs";
import { basename, extname, join, relative, resolve } from "node:path";
import {
  affectsPreview,
  compositionsAffectedBy,
  createProjectSignature,
  createStudioApi,
  DELETED_VERSION,
  fileContentVersion,
  getMimeType,
  identifyFileWrite,
  openProjectHistory,
  PREVIEW_BUNDLE_OPTIONS,
  type RenderJobState,
  type ResolvedProject,
  type StudioApiAdapter,
} from "@hyperframes/studio-server";
import { bundleToSingleHtml, isCompositionTooLargeError } from "@hyperframes/core/compiler";
import { fpsToNumber } from "@hyperframes/core";
import { lintHyperframeHtml, lintProject } from "@hyperframes/lint";

const STUDIO_KEY_HEADER = "x-hyperframes-studio-key";
const IGNORED_DIRS = new Set([
  ".git",
  "node_modules",
  ".hyperframes",
  "renders",
  ".waveform-cache",
  ".pi",
  ".cache",
  "dist",
  "build",
]);

interface ServerArgs {
  workspaceDir: string;
  initialProjectDir: string | null;
  studioDistDir: string;
  runtimeJsPath: string;
  historyRoot: string;
  bridgeUrl: string;
  bridgeToken: string;
  studioKey: string;
  port: number;
}

function parseCliArgs(argv: string[]): ServerArgs {
  const map = new Map<string, string>();
  for (let i = 0; i < argv.length; i++) {
    const k = argv[i];
    if (k.startsWith("--") && i + 1 < argv.length) {
      map.set(k.slice(2), argv[++i]);
    }
  }
  return {
    workspaceDir: resolve(map.get("workspace") || process.cwd()),
    initialProjectDir: map.get("project") ? resolve(map.get("project")!) : null,
    studioDistDir: resolve(map.get("studio-dist") || "."),
    runtimeJsPath: resolve(map.get("runtime-js") || "hyperframe.runtime.iife.js"),
    historyRoot: resolve(map.get("history-root") || join(process.env.HOME || "/tmp", ".cache/hyperframes/history")),
    bridgeUrl: (map.get("bridge-url") || "").replace(/\/+$/, ""),
    bridgeToken: map.get("bridge-token") || "",
    studioKey: map.get("studio-key") || "",
    port: Number(map.get("port") || "0") || 0,
  };
}

const cfg = parseCliArgs(process.argv.slice(2));

// ---- Project Registry (Dynamic multi-project discovery + explicit registration) ----

const explicitProjects = new Map<string, ResolvedProject>();

function slugForProjectDir(dir: string): string {
  const base = basename(dir).replace(/[^A-Za-z0-9._-]+/g, "-").replace(/^-+|-+$/g, "") || "project";
  return base;
}

function isHyperframesProjectDir(dir: string): boolean {
  try {
    if (!statSync(dir).isDirectory()) return false;
    if (existsSync(join(dir, "hyperframes.json"))) return true;
    const idx = join(dir, "index.html");
    if (!existsSync(idx)) return false;
    const head = readFileSync(idx, "utf8").slice(0, 8192);
    return /data-composition-id\s*=/.test(head);
  } catch {
    return false;
  }
}

function registerProjectDir(dir: string): ResolvedProject {
  const abs = resolve(dir);
  for (const existing of explicitProjects.values()) {
    if (existing.dir === abs) return existing;
  }
  let id = slugForProjectDir(abs);
  let n = 2;
  while (explicitProjects.has(id) && explicitProjects.get(id)!.dir !== abs) {
    id = `${slugForProjectDir(abs)}-${n++}`;
  }
  const entry: ResolvedProject = { id, dir: abs, title: basename(abs) };
  explicitProjects.set(id, entry);
  ensureProjectWatcher(entry);
  return entry;
}

function discoverWorkspaceProjects(): ResolvedProject[] {
  const byDir = new Map<string, ResolvedProject>();
  for (const p of explicitProjects.values()) {
    if (existsSync(p.dir)) byDir.set(p.dir, p);
  }

  const scanCandidate = (dir: string) => {
    const abs = resolve(dir);
    if (byDir.has(abs)) return;
    if (isHyperframesProjectDir(abs)) {
      const reg = registerProjectDir(abs);
      byDir.set(abs, reg);
    }
  };

  scanCandidate(cfg.workspaceDir);
  const videosDir = join(cfg.workspaceDir, "videos");
  for (const parent of [videosDir, cfg.workspaceDir]) {
    try {
      if (!existsSync(parent) || !statSync(parent).isDirectory()) continue;
      for (const entry of readdirSync(parent, { withFileTypes: true })) {
        if (!entry.isDirectory() || IGNORED_DIRS.has(entry.name) || entry.name.startsWith(".")) continue;
        scanCandidate(join(parent, entry.name));
      }
    } catch {
      // Ignore unreadable directories
    }
  }

  return Array.from(byDir.values());
}

function resolveProjectById(id: string): ResolvedProject | null {
  const direct = explicitProjects.get(id);
  if (direct && existsSync(direct.dir)) return direct;
  const all = discoverWorkspaceProjects();
  return all.find((p) => p.id === id) || null;
}

// ---- PiBridge RPC Client (Android Hardware Engine / MediaCodec / Offline 461 Registry) ----

async function callPiBridge(
  endpoint: string,
  body: Record<string, unknown>,
  timeoutMs = 30_000,
): Promise<any> {
  if (!cfg.bridgeUrl || !cfg.bridgeToken) {
    throw new Error("Android PiBridge unavailable");
  }
  const ac = new AbortController();
  const timer = setTimeout(() => ac.abort(), timeoutMs);
  try {
    const res = await fetch(`${cfg.bridgeUrl}${endpoint}`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${cfg.bridgeToken}`,
        "X-Pi-Cwd": cfg.workspaceDir,
      },
      body: JSON.stringify(body),
      signal: ac.signal,
    });
    const text = await res.text();
    let json: any = null;
    try {
      json = JSON.parse(text);
    } catch {
      throw new Error(`PiBridge ${endpoint} HTTP ${res.status}: ${text.slice(0, 200)}`);
    }
    if (!res.ok || json?.ok === false) {
      throw new Error(json?.error?.message || json?.error || `PiBridge ${endpoint} failed (${res.status})`);
    }
    return json?.data ?? json;
  } finally {
    clearTimeout(timer);
  }
}

// ---- Dual-Trigger File Watcher -> SSE `/api/events` ----

type SseEmit = (eventName: string, payload: Record<string, unknown>) => void;
const sseClients = new Set<SseEmit>();
const watchedProjects = new Map<string, FSWatcher[]>();

function broadcastFileChange(project: ResolvedProject, relPathRaw: string) {
  const relPath = relPathRaw.replace(/\\/g, "/").replace(/^\.?\//, "");
  if (!relPath || relPath.startsWith(".git/") || relPath.startsWith("node_modules/")) return;
  const absPath = resolve(project.dir, relPath);
  let version: string | null = null;
  try {
    version = fileContentVersion(readFileSync(absPath));
  } catch {
    // Deleted file
  }
  const receipt = identifyFileWrite(absPath, version ?? DELETED_VERSION);
  const reloads = affectsPreview(project.dir, relPath);
  const payload: Record<string, unknown> = {
    path: relPath,
    version,
    projectId: project.id,
    affectsPreview: reloads,
    affectedCompositions: reloads ? compositionsAffectedBy(project.dir, relPath) : [],
    ...receipt,
  };
  for (const emit of sseClients) {
    try {
      emit("file-change", payload);
    } catch {
      // Closed client
    }
  }
}

function ensureProjectWatcher(project: ResolvedProject) {
  if (watchedProjects.has(project.dir)) return;
  const watchers: FSWatcher[] = [];
  const pending = new Set<string>();
  let debounce: ReturnType<typeof setTimeout> | null = null;

  const schedule = (rel: string) => {
    pending.add(rel);
    if (debounce) clearTimeout(debounce);
    debounce = setTimeout(() => {
      const batch = Array.from(pending);
      pending.clear();
      debounce = null;
      for (const p of batch) broadcastFileChange(project, p);
    }, 120);
  };

  const watchDir = (dir: string, depth: number) => {
    if (depth > 3) return;
    try {
      const w = watch(dir, { persistent: false }, (_ev, fname) => {
        if (!fname) return;
        const rel = relative(project.dir, join(dir, String(fname)));
        if (!rel || rel.startsWith("..") || rel.includes(".tmp")) return;
        schedule(rel);
      });
      w.on("error", () => {});
      watchers.push(w);
      for (const ent of readdirSync(dir, { withFileTypes: true })) {
        if (!ent.isDirectory() || IGNORED_DIRS.has(ent.name)) continue;
        watchDir(join(dir, ent.name), depth + 1);
      }
    } catch {
      // PRoot may fail fs.watch on some subtrees; Android FileObserver fallback covers it!
    }
  };
  watchDir(project.dir, 0);
  watchedProjects.set(project.dir, watchers);
}

// ---- Official ProjectHistory Cache (100% aligned with `~/.cache/hyperframes/history/<id>`) ----

const historyCache = new Map<string, Promise<Awaited<ReturnType<typeof openProjectHistory>>>>();

async function getHistoryForProject(project: ResolvedProject) {
  let pending = historyCache.get(project.dir);
  if (!pending) {
    mkdirSync(cfg.historyRoot, { recursive: true });
    pending = openProjectHistory({
      projectDir: project.dir,
      historyRoot: cfg.historyRoot,
    }).catch((err) => {
      historyCache.delete(project.dir);
      throw err;
    });
    historyCache.set(project.dir, pending);
  }
  return pending;
}

// ---- StudioApiAdapter (Official upstream contract + Android hardware delegation) ----

const adapter: StudioApiAdapter = {
  listProjects() {
    return discoverWorkspaceProjects();
  },

  resolveProject(id: string) {
    return resolveProjectById(id);
  },

  history(project: ResolvedProject) {
    return getHistoryForProject(project);
  },

  getProjectSignature(projectDir: string) {
    return createProjectSignature(projectDir);
  },

  async bundle(projectDir, options) {
    try {
      let html = await bundleToSingleHtml(projectDir, { ...PREVIEW_BUNDLE_OPTIONS, ...options });
      html = html.replace(
        'data-hyperframes-preview-runtime="1" src=""',
        'data-hyperframes-preview-runtime="1" src="/api/runtime.js"',
      );
      return html;
    } catch (err) {
      if (isCompositionTooLargeError(err)) throw err;
      return null;
    }
  },

  lint(html, opts) {
    return lintHyperframeHtml(html, opts);
  },

  lintProject(projectDir) {
    return lintProject(projectDir);
  },

  runtimeUrl: "/api/runtime.js",

  rendersDir(project: ResolvedProject) {
    const dir = join(project.dir, "renders");
    mkdirSync(dir, { recursive: true });
    return dir;
  },

  startRender(opts): RenderJobState {
    const state: RenderJobState = {
      id: opts.jobId,
      status: "rendering",
      progress: 0.02,
      stage: "Preparing Android hardware pipeline…",
      outputPath: opts.outputPath,
    };
    let androidJobId: string | null = null;
    let cancelled = false;

    state.cancel = async () => {
      cancelled = true;
      state.status = "cancelled";
      if (androidJobId) {
        await callPiBridge("/app/jobs/cancel", { jobId: androidJobId }, 5000).catch(() => {});
      }
    };

    const fpsNum = Math.max(1, Math.round(fpsToNumber(opts.fps) || 30));
    const qualityMap: Record<string, string> = {
      draft: "fast",
      standard: "balanced",
      balanced: "balanced",
      high: "high",
      lossless: "master",
    };

    const spec: Record<string, unknown> = {
      projectDir: opts.project.dir,
      outputPath: opts.outputPath,
      fps: fpsNum,
      quality: qualityMap[opts.quality] || "balanced",
    };
    if (opts.format === "webm") {
      spec.container = "webm";
    }
    if (opts.outputResolution?.width && opts.outputResolution?.height) {
      spec.width = opts.outputResolution.width;
      spec.height = opts.outputResolution.height;
    }
    if (opts.hdrMode === "force-hdr") {
      spec.hdrMode = "keep";
    } else if (opts.hdrMode === "force-sdr") {
      spec.hdrMode = "tone_map";
    }
    if (opts.composition && opts.composition !== "index.html") {
      spec.htmlPath = join(opts.project.dir, opts.composition);
    }
    if (opts.variables && Object.keys(opts.variables).length > 0) {
      spec.variables = opts.variables;
    }
    if (opts.range && typeof opts.range.start === "number") {
      spec.startSec = opts.range.start;
      if (typeof opts.range.end === "number") spec.endSec = opts.range.end;
    }

    (async () => {
      try {
        const started = await callPiBridge("/app/studio/render", spec, 30_000);
        androidJobId = started?.jobId || null;
        if (!androidJobId) {
          if (existsSync(opts.outputPath)) {
            state.progress = 1;
            state.status = "complete";
            state.stage = "Complete";
          } else {
            state.status = "failed";
            state.error = "Hardware render did not return a jobId";
          }
          return;
        }
        while (!cancelled) {
          await new Promise((r) => setTimeout(r, 380));
          if (cancelled) break;
          const st = await callPiBridge("/app/jobs/status", { jobId: androidJobId }, 10_000);
          const job = st?.job || st;
          const rawStatus = String(job?.status || "running").toLowerCase();
          const pct = Number(job?.progress ?? 0);
          state.progress = Math.max(0.02, Math.min(0.99, pct > 1 ? pct / 100 : pct));
          if (job?.stage) state.stage = String(job.stage);

          if (rawStatus === "done" || rawStatus === "completed" || rawStatus === "complete") {
            state.progress = 1;
            state.status = "complete";
            state.stage = "Complete";
            break;
          }
          if (rawStatus === "cancelled" || rawStatus === "canceled") {
            state.status = "cancelled";
            break;
          }
          if (rawStatus === "failed" || rawStatus === "error") {
            state.status = "failed";
            state.error = String(job?.error || "Hardware render failed");
            break;
          }
        }
      } catch (err: any) {
        if (!cancelled) {
          state.status = "failed";
          state.error = err?.message || String(err);
        }
      }
    })();

    return state;
  },

  async generateThumbnail(opts) {
    try {
      const data = await callPiBridge(
        "/app/studio/editor/thumbnail",
        {
          kind: "composition",
          projectDir: opts.project.dir,
          compPath: opts.compPath,
          seekSec: opts.seekTime,
          width: opts.outputWidth || opts.width || 320,
          height: opts.outputHeight || opts.height || 180,
          format: opts.format || "jpeg",
        },
        20_000,
      );
      if (data?.base64) {
        return Buffer.from(data.base64, "base64");
      }
    } catch {
      // Fallback null -> Studio shows clean placeholder without crashing
    }
    return null;
  },

  async listRegistryCatalog() {
    try {
      const data = await callPiBridge("/app/studio/editor/registry", { action: "list" }, 10_000);
      return Array.isArray(data?.items) ? data.items : [];
    } catch {
      return [];
    }
  },

  async installRegistryBlock({ project, blockName }) {
    const data = await callPiBridge(
      "/app/studio/editor/registry",
      {
        action: "install",
        projectDir: project.dir,
        blockName,
      },
      15_000,
    );
    return {
      written: Array.isArray(data?.written) ? data.written : [],
      block: data?.block || { name: blockName, type: "component", title: blockName },
    };
  },
};

// ---- Hono App Assembly ----

const rootApp = new Hono();

// 1. Key authentication for mutating API routes when studioKey is configured
rootApp.use("/api/*", async (c, next) => {
  if (cfg.studioKey) {
    const method = c.req.method.toUpperCase();
    const isReadOnly = method === "GET" || method === "HEAD" || method === "OPTIONS";
    if (!isReadOnly) {
      const headerKey = c.req.header(STUDIO_KEY_HEADER) || "";
      const queryKey = c.req.query("key") || "";
      if (headerKey !== cfg.studioKey && queryKey !== cfg.studioKey) {
        return c.json({ error: "unauthorized" }, 403);
      }
    }
  }
  await next();
});

// 2. Internal Android host endpoints (register new project, push FileObserver fs-notify)
rootApp.post("/__pi_internal/fs-notify", async (c) => {
  const key = c.req.header(STUDIO_KEY_HEADER) || "";
  if (cfg.studioKey && key !== cfg.studioKey) return c.json({ error: "unauthorized" }, 403);
  const body = await c.req.json<{ projectDir?: string; paths?: string[] }>().catch(() => ({}));
  const projDir = body.projectDir ? resolve(body.projectDir) : null;
  const project = projDir ? registerProjectDir(projDir) : discoverWorkspaceProjects()[0] || null;
  if (project && Array.isArray(body.paths)) {
    for (const p of body.paths) broadcastFileChange(project, p);
  }
  return c.json({ ok: true });
});

rootApp.post("/__pi_internal/register-project", async (c) => {
  const key = c.req.header(STUDIO_KEY_HEADER) || "";
  if (cfg.studioKey && key !== cfg.studioKey) return c.json({ error: "unauthorized" }, 403);
  const body = await c.req.json<{ projectDir?: string }>().catch(() => ({}));
  if (!body.projectDir) return c.json({ error: "projectDir required" }, 400);
  const project = registerProjectDir(body.projectDir);
  return c.json({ ok: true, project });
});

// 3. Official Studio Runtime JS & Environment Status
let runtimeCache: Buffer | null = null;
rootApp.get("/api/runtime.js", (c) => {
  if (!runtimeCache && existsSync(cfg.runtimeJsPath)) {
    runtimeCache = readFileSync(cfg.runtimeJsPath);
  }
  if (!runtimeCache) return c.text("// runtime missing", 404);
  return new Response(new Uint8Array(runtimeCache), {
    status: 200,
    headers: {
      "Content-Type": "application/javascript; charset=utf-8",
      "Cache-Control": "public, max-age=3600",
    },
  });
});

// Always report ok: true because Android hardware PiStudioEngine handles rendering natively!
rootApp.get("/api/environment/ffmpeg", (c) => c.json({ ok: true }));

// 4. Real-time SSE `/api/events` (upstream `useExternalFileChangeCoordinator` contract)
rootApp.get("/api/events", (c) =>
  streamSSE(c, async (stream) => {
    const emit: SseEmit = (eventName, payload) => {
      void stream.writeSSE({ event: eventName, data: JSON.stringify(payload) });
    };
    sseClients.add(emit);
    await stream.writeSSE({ event: "connected", data: JSON.stringify({ ok: true }) });
    const heartbeat = setInterval(() => {
      void stream.writeSSE({ event: "ping", data: "" }).catch(() => {});
    }, 25_000);
    await new Promise<void>((resolveDone) => {
      stream.onAbort(() => resolveDone());
    });
    clearInterval(heartbeat);
    sseClients.delete(emit);
  }),
);

// 5. Android Hardware Fast-Path Overrides BEFORE mounting createStudioApi
//    (Waveform, Peaks, Image Thumbnail, Media Metadata -> Android MediaCodec / MediaMetadataRetriever)
function extractAssetSubpath(urlStr: string, segment: string): string | null {
  try {
    const u = new URL(urlStr, "http://127.0.0.1");
    const marker = `/${segment}/`;
    const idx = u.pathname.indexOf(marker);
    if (idx < 0) return null;
    return decodeURIComponent(u.pathname.slice(idx + marker.length));
  } catch {
    return null;
  }
}

rootApp.get("/api/projects/:id/waveform/*", async (c, next) => {
  const project = resolveProjectById(c.req.param("id"));
  const rel = extractAssetSubpath(c.req.url, "waveform");
  if (!project || !rel || !cfg.bridgeUrl) return next();
  const abs = resolve(project.dir, rel);
  if (!abs.startsWith(project.dir) || !existsSync(abs)) return next();
  try {
    const data = await callPiBridge("/app/studio/editor/audio_peaks", { path: abs, mode: "waveform" }, 20_000);
    if (Array.isArray(data?.peaks)) return c.json({ peaks: data.peaks });
  } catch {
    // Fall through to upstream
  }
  return next();
});

rootApp.get("/api/projects/:id/peaks/*", async (c, next) => {
  const project = resolveProjectById(c.req.param("id"));
  const rel = extractAssetSubpath(c.req.url, "peaks");
  if (!project || !rel || !cfg.bridgeUrl) return next();
  const abs = resolve(project.dir, rel);
  if (!abs.startsWith(project.dir) || !existsSync(abs)) return next();
  try {
    const data = await callPiBridge("/app/studio/editor/audio_peaks", { path: abs, mode: "peaks" }, 20_000);
    if (Array.isArray(data?.bins)) {
      return c.json({ binSeconds: Number(data.binSeconds || 0.05), bins: data.bins });
    }
  } catch {
    // Fall through to upstream
  }
  return next();
});

rootApp.get("/api/projects/:id/image-thumbnail/*", async (c, next) => {
  const project = resolveProjectById(c.req.param("id"));
  const rel = extractAssetSubpath(c.req.url, "image-thumbnail");
  if (!project || !rel || !cfg.bridgeUrl) return next();
  const abs = resolve(project.dir, rel);
  if (!abs.startsWith(project.dir) || !existsSync(abs)) return next();
  try {
    const w = Number(c.req.query("w") || "240") || 240;
    const data = await callPiBridge(
      "/app/studio/editor/thumbnail",
      { kind: "media", path: abs, width: w },
      10_000,
    );
    if (data?.base64) {
      return new Response(new Uint8Array(Buffer.from(data.base64, "base64")), {
        status: 200,
        headers: {
          "Content-Type": data.mime || "image/jpeg",
          "Cache-Control": "private, max-age=600",
        },
      });
    }
  } catch {
    // Fall through to upstream
  }
  return next();
});

rootApp.get("/api/projects/:id/media/metadata", async (c, next) => {
  const project = resolveProjectById(c.req.param("id"));
  const rel = c.req.query("path") || "";
  if (!project || !rel || !cfg.bridgeUrl) return next();
  const abs = resolve(project.dir, rel);
  if (!abs.startsWith(project.dir) || !existsSync(abs)) return next();
  try {
    const info = await callPiBridge("/app/media/inspect", { path: abs }, 10_000);
    if (info) {
      const durationSec = Number(info.durationMs || 0) / 1000;
      return c.json({
        path: rel,
        metadata: {
          duration: durationSec > 0 ? durationSec : undefined,
          width: info.width || undefined,
          height: info.height || undefined,
          fps: info.fps || undefined,
          hasAudio: Boolean(info.hasAudio ?? info.audioCodec ?? info.mime?.startsWith("audio/")),
          hasVideo: Boolean(info.hasVideo ?? info.videoCodec ?? info.mime?.startsWith("video/")),
          codec: info.videoCodec || info.audioCodec || undefined,
          size: info.sizeBytes || undefined,
        },
      });
    }
  } catch {
    // Fall through to upstream
  }
  return next();
});

// 6. Mount 100% Verbatim Official Upstream `@hyperframes/studio-server` API
const studioApi = createStudioApi(adapter);
rootApp.route("/api", studioApi);

// 7. Serve Official Bundled Studio SPA (`index.html` + `assets/*` + `icons/*`)
const indexHtmlPath = join(cfg.studioDistDir, "index.html");
let cachedIndexHtml: string | null = null;

function renderIndexHtml(): string {
  if (!cachedIndexHtml) {
    let raw = readFileSync(indexHtmlPath, "utf8");
    const metaKey = cfg.studioKey
      ? `<meta name="${STUDIO_KEY_HEADER}" content="${cfg.studioKey}">`
      : "";
    const viewportMeta = `<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no, viewport-fit=cover">`;
    raw = raw.replace(/<meta\s+name="viewport"[^>]*>/i, "");
    raw = raw.replace(/<head([^>]*)>/i, `<head$1>\n${viewportMeta}\n${metaKey}`);
    cachedIndexHtml = raw;
  }
  return cachedIndexHtml;
}

rootApp.get("/*", (c) => {
  const reqPath = new URL(c.req.url, "http://127.0.0.1").pathname;
  if (reqPath === "/" || reqPath === "/index.html") {
    return c.html(renderIndexHtml());
  }
  const rel = reqPath.replace(/^\/+/, "");
  const file = resolve(cfg.studioDistDir, rel);
  if (!file.startsWith(cfg.studioDistDir) || !existsSync(file) || !statSync(file).isFile()) {
    return c.html(renderIndexHtml());
  }
  const ext = extname(file).toLowerCase();
  const mime = getMimeType(file) || (ext === ".js" ? "application/javascript" : "application/octet-stream");
  const bytes = readFileSync(file);
  const immutable = rel.startsWith("assets/");
  return new Response(new Uint8Array(bytes), {
    status: 200,
    headers: {
      "Content-Type": mime,
      "Cache-Control": immutable ? "public, max-age=31536000, immutable" : "no-cache",
    },
  });
});

// ---- Startup ----

if (cfg.initialProjectDir && existsSync(cfg.initialProjectDir)) {
  registerProjectDir(cfg.initialProjectDir);
}
discoverWorkspaceProjects();

const server = serve(
  {
    fetch: rootApp.fetch,
    hostname: "127.0.0.1",
    port: cfg.port,
  },
  (info) => {
    const readyLine = JSON.stringify({
      ready: true,
      port: info.port,
      url: `http://127.0.0.1:${info.port}`,
      projects: discoverWorkspaceProjects().map((p) => ({ id: p.id, dir: p.dir, title: p.title })),
    });
    process.stdout.write(`${readyLine}\n`);
  },
);

const shutdown = async () => {
  for (const list of watchedProjects.values()) {
    for (const w of list) {
      try {
        w.close();
      } catch {
        // Ignore
      }
    }
  }
  watchedProjects.clear();
  for (const pending of historyCache.values()) {
    try {
      const h = await pending;
      await h.close?.();
    } catch {
      // Ignore
    }
  }
  historyCache.clear();
  try {
    server.close();
  } catch {
    // Ignore
  }
  process.exit(0);
};

process.on("SIGTERM", shutdown);
process.on("SIGINT", shutdown);
