import { serve } from "@hono/node-server";
import { Hono } from "hono";
import { streamSSE } from "hono/streaming";
import { execFile } from "node:child_process";
import {
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  statSync,
  watch,
  writeFileSync,
  type FSWatcher,
} from "node:fs";
import { homedir } from "node:os";
import { basename, dirname, extname, join, relative, resolve } from "node:path";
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
import { findFfBinary } from "@hyperframes/parsers/ff-binaries";
import {
  registerFreezeFrameRoutes,
  type FrameExtractor,
} from "./packages/studio-server/src/routes/freezeFrame.js";
import {
  registerLoudnessRoutes,
  type MeasureLoudness,
} from "./packages/studio-server/src/routes/loudness.js";
import { measureAudio } from "./packages/studio-server/src/helpers/loudness.js";

const STUDIO_KEY_HEADER = "x-hyperframes-studio-key";

const IGNORED_DIRS = new Set([
  ".cache", ".git", ".hyperframes", ".next", ".thumbnails", ".transcode-cache",
  ".vite", ".waveform-cache", ".pi", "build", "coverage", "dist",
  "node_modules", "outputs", "renders",
]);

const RENDER_TEMP_DIR_REGEX =
  /^(?:work-[0-9a-f-]+|hf-render|\..+\.hf-transaction)-[A-Za-z0-9]{6}$/;

const PROJECT_MARKER_FILES = ["hyperframes.json", "meta.json", "project.json"] as const;

const NATIVE_HW_PREVIEW_EXTS = new Set([
  ".mp4", ".m4v", ".mov", ".webm", ".mkv", ".3gp",
  ".mp3", ".aac", ".m4a", ".wav", ".ogg", ".flac",
  ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg",
]);

function isIgnoredDirName(name: string): boolean {
  if (!name) return true;
  if (IGNORED_DIRS.has(name)) return true;
  if (RENDER_TEMP_DIR_REGEX.test(name)) return true;
  if (name.startsWith(".") && name !== "." && name !== "..") return true;
  return false;
}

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
    if (k.startsWith("--") && i + 1 < argv.length) map.set(k.slice(2), argv[++i]);
  }
  return {
    workspaceDir: resolve(map.get("workspace") || process.cwd()),
    initialProjectDir: map.get("project") ? resolve(map.get("project")!) : null,
    studioDistDir: resolve(map.get("studio-dist") || "."),
    runtimeJsPath: resolve(map.get("runtime-js") || "hyperframe.runtime.iife.js"),
    historyRoot: resolve(
      map.get("history-root") || join(process.env.HOME || "/tmp", ".cache/hyperframes/history"),
    ),
    bridgeUrl: (map.get("bridge-url") || "").replace(/\/+$/, ""),
    bridgeToken: map.get("bridge-token") || "",
    studioKey: map.get("studio-key") || "",
    port: Number(map.get("port") || "0") || 0,
  };
}

const cfg = parseCliArgs(process.argv.slice(2));

let cachedLocalFfmpeg: string | null | undefined;
function getLocalFfmpegPath(): string | null {
  if (cachedLocalFfmpeg === undefined) {
    try {
      cachedLocalFfmpeg = findFfBinary("ffmpeg", { configuredMustExist: true }) || null;
    } catch {
      cachedLocalFfmpeg = null;
    }
  }
  return cachedLocalFfmpeg;
}

const explicitProjects = new Map<string, ResolvedProject>();

function slugForProjectDir(dir: string): string {
  return basename(dir).replace(/[^A-Za-z0-9._-]+/g, "-").replace(/^-+|-+$/g, "") || "project";
}

function isHyperframesProjectDir(dir: string): boolean {
  try {
    if (!statSync(dir).isDirectory()) return false;
    const idx = join(dir, "index.html");
    if (!existsSync(idx) || !statSync(idx).isFile()) return false;
    for (const marker of PROJECT_MARKER_FILES) {
      if (existsSync(join(dir, marker))) return true;
    }
    const head = readFileSync(idx, "utf8").slice(0, 8192);
    return /data-composition-id\s*=/i.test(head);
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
    if (isHyperframesProjectDir(abs)) byDir.set(abs, registerProjectDir(abs));
  };
  scanCandidate(cfg.workspaceDir);
  const videosDir = join(cfg.workspaceDir, "videos");
  if (existsSync(videosDir)) {
    try {
      if (statSync(videosDir).isDirectory()) {
        for (const entry of readdirSync(videosDir, { withFileTypes: true })) {
          if (!entry.isDirectory() || isIgnoredDirName(entry.name)) continue;
          scanCandidate(join(videosDir, entry.name));
        }
      }
    } catch {}
  }
  try {
    if (existsSync(cfg.workspaceDir) && statSync(cfg.workspaceDir).isDirectory()) {
      for (const child of readdirSync(cfg.workspaceDir, { withFileTypes: true })) {
        if (!child.isDirectory() || isIgnoredDirName(child.name)) continue;
        const childPath = join(cfg.workspaceDir, child.name);
        scanCandidate(childPath);
        if (child.name !== "videos") {
          try {
            for (const grand of readdirSync(childPath, { withFileTypes: true })) {
              if (!grand.isDirectory() || isIgnoredDirName(grand.name)) continue;
              scanCandidate(join(childPath, grand.name));
            }
          } catch {}
        }
      }
    }
  } catch {}
  return Array.from(byDir.values());
}

function resolveProjectById(id: string): ResolvedProject | null {
  const direct = explicitProjects.get(id);
  if (direct && existsSync(direct.dir)) return direct;
  return discoverWorkspaceProjects().find((p) => p.id === id) || null;
}

async function callPiBridge(
  endpoint: string,
  body: Record<string, unknown>,
  timeoutMs = 30_000,
): Promise<any> {
  if (!cfg.bridgeUrl || !cfg.bridgeToken) throw new Error("Android PiBridge unavailable");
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
    try { json = JSON.parse(text); } catch {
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

function reportExportProgress(isRunning: boolean, progressPct: number, stage: string) {
  if (!cfg.bridgeUrl || !cfg.bridgeToken) return;
  void callPiBridge(
    "/app/studio/editor/export_progress",
    { isRunning, progress: Math.max(0, Math.min(100, Math.round(progressPct))), stage },
    3_000,
  ).catch(() => {});
}

type SseEmit = (eventName: string, payload: Record<string, unknown>) => void;
const sseClients = new Set<SseEmit>();
const watchedProjects = new Map<string, FSWatcher[]>();

function broadcastFileChange(project: ResolvedProject, relPathRaw: string) {
  const relPath = relPathRaw.replace(/\\/g, "/").replace(/^\.?\//, "");
  if (!relPath || relPath.startsWith(".git/") || relPath.startsWith("node_modules/")) return;
  const absPath = resolve(project.dir, relPath);
  let version: string | null = null;
  try { version = fileContentVersion(readFileSync(absPath)); } catch {}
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
    try { emit("file-change", payload); } catch {}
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
        if (!ent.isDirectory() || isIgnoredDirName(ent.name)) continue;
        watchDir(join(dir, ent.name), depth + 1);
      }
    } catch {}
  };
  watchDir(project.dir, 0);
  watchedProjects.set(project.dir, watchers);
}

const historyCache = new Map<string, Promise<Awaited<ReturnType<typeof openProjectHistory>>>>();
async function getHistoryForProject(project: ResolvedProject) {
  let pending = historyCache.get(project.dir);
  if (!pending) {
    mkdirSync(cfg.historyRoot, { recursive: true });
    pending = openProjectHistory({ projectDir: project.dir, historyRoot: cfg.historyRoot }).catch((err) => {
      historyCache.delete(project.dir);
      throw err;
    });
    historyCache.set(project.dir, pending);
  }
  return pending;
}

const adapter: StudioApiAdapter = {
  listProjects() { return discoverWorkspaceProjects(); },
  resolveProject(id: string) { return resolveProjectById(id); },
  history(project: ResolvedProject) { return getHistoryForProject(project); },
  getProjectSignature(projectDir: string) { return createProjectSignature(projectDir); },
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
  lint(html, opts) { return lintHyperframeHtml(html, opts); },
  lintProject(projectDir) { return lintProject(projectDir); },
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
    reportExportProgress(true, 2, state.stage || "Rendering");

    state.cancel = async () => {
      cancelled = true;
      state.status = "cancelled";
      reportExportProgress(false, 0, "");
      if (androidJobId) await callPiBridge("/app/jobs/cancel", { jobId: androidJobId }, 5000).catch(() => {});
    };

    const fpsNum = Math.max(1, Math.round(fpsToNumber(opts.fps) || 30));
    const qualityMap: Record<string, string> = {
      draft: "fast", standard: "balanced", balanced: "balanced", high: "high", lossless: "master",
    };
    const spec: Record<string, unknown> = {
      projectDir: opts.project.dir,
      outputPath: opts.outputPath,
      fps: fpsNum,
      quality: qualityMap[opts.quality] || "balanced",
    };
    if (opts.format === "webm") spec.container = "webm";
    if (opts.outputResolution?.width && opts.outputResolution?.height) {
      spec.width = opts.outputResolution.width;
      spec.height = opts.outputResolution.height;
    }
    if (opts.hdrMode === "force-hdr") spec.hdrMode = "keep";
    else if (opts.hdrMode === "force-sdr") spec.hdrMode = "tone_map";
    if (opts.composition && opts.composition !== "index.html") {
      spec.htmlPath = join(opts.project.dir, opts.composition);
    }
    if (opts.variables && Object.keys(opts.variables).length > 0) spec.variables = opts.variables;
    if (opts.range && typeof opts.range.start === "number") {
      spec.startSec = opts.range.start;
      if (typeof opts.range.end === "number") spec.endSec = opts.range.end;
    }

    (async () => {
      let lastReportedPct = 2;
      try {
        const started = await callPiBridge("/app/studio/render", spec, 30_000);
        androidJobId = started?.jobId || null;
        if (!androidJobId) {
          if (existsSync(opts.outputPath)) {
            state.progress = 1; state.status = "complete"; state.stage = "Complete";
            reportExportProgress(false, 100, "Complete");
          } else {
            state.status = "failed"; state.error = "Hardware render did not return a jobId";
            reportExportProgress(false, 0, "");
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
          const intPct = Math.round(state.progress * 100);
          if (intPct !== lastReportedPct) {
            lastReportedPct = intPct;
            reportExportProgress(true, intPct, state.stage || "Rendering");
          }
          if (rawStatus === "done" || rawStatus === "completed" || rawStatus === "complete") {
            state.progress = 1; state.status = "complete"; state.stage = "Complete";
            reportExportProgress(false, 100, "Complete");
            break;
          }
          if (rawStatus === "cancelled" || rawStatus === "canceled") {
            state.status = "cancelled";
            reportExportProgress(false, 0, "");
            break;
          }
          if (rawStatus === "failed" || rawStatus === "error") {
            state.status = "failed"; state.error = String(job?.error || "Hardware render failed");
            reportExportProgress(false, 0, "");
            break;
          }
        }
      } catch (err: any) {
        if (!cancelled) {
          state.status = "failed"; state.error = err?.message || String(err);
          reportExportProgress(false, 0, "");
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
      if (data?.base64) return Buffer.from(data.base64, "base64");
    } catch {}
    return null;
  },
  async listRegistryCatalog() {
    try {
      const data = await callPiBridge("/app/studio/editor/registry", { action: "list" }, 10_000);
      return Array.isArray(data?.items) ? data.items : [];
    } catch { return []; }
  },
  async installRegistryBlock({ project, blockName }) {
    const data = await callPiBridge(
      "/app/studio/editor/registry",
      { action: "install", projectDir: project.dir, blockName },
      15_000,
    );
    return {
      written: Array.isArray(data?.written) ? data.written : [],
      block: data?.block || { name: blockName, type: "component", title: blockName },
    };
  },
};

const rootApp = new Hono();

if (cfg.studioKey) {
  rootApp.use("/api/*", async (c, next) => {
    const reqPath = new URL(c.req.url, "http://127.0.0.1").pathname;
    if (
      reqPath === "/api/runtime.js" ||
      reqPath === "/api/events" ||
      reqPath.includes("/preview/") ||
      reqPath.includes("/renders/file/") ||
      reqPath.includes("/thumbnail/") ||
      reqPath.includes("/image-thumbnail/") ||
      reqPath.startsWith("/api/fonts/file")
    ) return next();
    const provided =
      c.req.header(STUDIO_KEY_HEADER) ||
      new URL(c.req.url, "http://127.0.0.1").searchParams.get("key") ||
      "";
    const method = c.req.method.toUpperCase();
    const isMutating = method !== "GET" && method !== "HEAD" && method !== "OPTIONS";
    if (isMutating) {
      if (provided !== cfg.studioKey) return c.json({ error: "forbidden" }, 403);
    } else if (provided && provided !== cfg.studioKey) {
      return c.json({ error: "unauthorized" }, 401);
    }
    return next();
  });
}

function checkInternalAuth(c: any): boolean {
  if (!cfg.studioKey) return true;
  return c.req.header(STUDIO_KEY_HEADER) === cfg.studioKey;
}

rootApp.post("/__pi_internal/fs-notify", async (c) => {
  if (!checkInternalAuth(c)) return c.json({ error: "forbidden" }, 403);
  const body = await c.req.json<{ projectDir?: string; paths?: string[] }>().catch(() => ({}));
  if (!body.projectDir) return c.json({ error: "projectDir required" }, 400);
  const project = registerProjectDir(body.projectDir);
  const paths = Array.isArray(body.paths) ? body.paths : ["index.html"];
  for (const p of paths) broadcastFileChange(project, p);
  return c.json({ ok: true, clients: sseClients.size });
});

rootApp.post("/__pi_internal/register-project", async (c) => {
  if (!checkInternalAuth(c)) return c.json({ error: "forbidden" }, 403);
  const body = await c.req.json<{ projectDir?: string }>().catch(() => ({}));
  if (!body.projectDir) return c.json({ error: "projectDir required" }, 400);
  return c.json({ ok: true, project: registerProjectDir(body.projectDir) });
});

let runtimeCache: Buffer | null = null;
rootApp.get("/api/runtime.js", (c) => {
  if (!runtimeCache && existsSync(cfg.runtimeJsPath)) runtimeCache = readFileSync(cfg.runtimeJsPath);
  if (!runtimeCache) return c.text("// runtime missing", 404);
  return new Response(new Uint8Array(runtimeCache), {
    status: 200,
    headers: { "Content-Type": "application/javascript; charset=utf-8", "Cache-Control": "public, max-age=3600" },
  });
});

rootApp.get("/api/environment/ffmpeg", (c) =>
  c.json({ ok: true, engine: "android-hardware", localFfmpeg: Boolean(getLocalFfmpegPath()) }),
);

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
    await new Promise<void>((resolveDone) => stream.onAbort(() => resolveDone()));
    clearInterval(heartbeat);
    sseClients.delete(emit);
  }),
);

function extractAssetSubpath(urlStr: string, segment: string): string | null {
  try {
    const u = new URL(urlStr, "http://127.0.0.1");
    const marker = `/${segment}/`;
    const idx = u.pathname.indexOf(marker);
    if (idx < 0) return null;
    return decodeURIComponent(u.pathname.slice(idx + marker.length));
  } catch { return null; }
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
  } catch {}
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
    if (Array.isArray(data?.bins)) return c.json({ binSeconds: Number(data.binSeconds || 0.05), bins: data.bins });
  } catch {}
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
    const data = await callPiBridge("/app/studio/editor/thumbnail", { kind: "media", path: abs, width: w }, 10_000);
    if (data?.base64) {
      return new Response(new Uint8Array(Buffer.from(data.base64, "base64")), {
        status: 200,
        headers: { "Content-Type": data.mime || "image/jpeg", "Cache-Control": "private, max-age=600" },
      });
    }
  } catch {}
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
  } catch {}
  return next();
});

const hybridFrameExtractor: FrameExtractor = async (args, signal) => {
  let seekSec = 0, inputPath = "";
  const outputPath = args[args.length - 1] || "";
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "-ss" && i + 1 < args.length) seekSec = Number(args[i + 1]) || 0;
    else if (args[i] === "-i" && i + 1 < args.length) inputPath = args[i + 1] || "";
  }
  if (cfg.bridgeUrl && inputPath && outputPath && existsSync(inputPath)) {
    try {
      const data = await callPiBridge(
        "/app/studio/editor/thumbnail",
        { kind: "media", path: inputPath, seekSec, format: "png", exact: true, fullRes: true },
        20_000,
      );
      if (data?.base64) {
        mkdirSync(dirname(outputPath), { recursive: true });
        writeFileSync(outputPath, Buffer.from(data.base64, "base64"));
        return { ok: true };
      }
    } catch {}
  }
  const ffmpeg = getLocalFfmpegPath();
  if (!ffmpeg) return { ok: false, error: "Unable to extract freeze frame (Android hardware bridge & ffmpeg unavailable)" };
  return new Promise((resolvePromise) => {
    const child = execFile(ffmpeg, args, { timeout: 30_000, windowsHide: true }, (err, _o, stderr) => {
      resolvePromise(err ? { ok: false, error: String(stderr || err.message) } : { ok: true });
    });
    signal.addEventListener("abort", () => { try { child.kill("SIGKILL"); } catch {} });
  });
};
const freezeApi = new Hono();
registerFreezeFrameRoutes(freezeApi, adapter, hybridFrameExtractor);
rootApp.route("/api", freezeApi);

const hybridLoudnessMeasure: MeasureLoudness = async (file, win) => {
  if (cfg.bridgeUrl) {
    try {
      const data = await callPiBridge(
        "/app/studio/editor/audio_loudness",
        { path: file, mediaStart: win.mediaStart ?? 0, duration: win.duration ?? null, playbackRate: win.playbackRate ?? 1 },
        30_000,
      );
      if (typeof data?.integratedLufs === "number" && Number.isFinite(data.integratedLufs)) {
        return {
          integratedLufs: data.integratedLufs,
          truePeakDbfs: typeof data.truePeakDbfs === "number" && Number.isFinite(data.truePeakDbfs) ? data.truePeakDbfs : -1.0,
        };
      }
    } catch {}
  }
  const ffmpeg = getLocalFfmpegPath();
  if (!ffmpeg) throw new Error("Audio loudness measurement requires Android hardware bridge or local ffmpeg");
  return measureAudio(ffmpeg, file, win);
};
const loudnessApi = new Hono();
registerLoudnessRoutes(loudnessApi, adapter, hybridLoudnessMeasure);
rootApp.route("/api", loudnessApi);

const PCM_RATES = new Set([48_000, 24_000]);
rootApp.get("/api/projects/:id/pcm/*", async (c, next) => {
  const rate = Number(c.req.query("rate"));
  const all = c.req.query("channels") === "all";
  if (!PCM_RATES.has(rate)) return c.json({ error: "rate must be 48000 or 24000" }, 400);
  const project = resolveProjectById(c.req.param("id"));
  const rel = extractAssetSubpath(c.req.url, "pcm");
  if (!project || !rel) return next();
  const abs = resolve(project.dir, rel);
  if (!abs.startsWith(project.dir) || !existsSync(abs)) return next();

  if (cfg.bridgeUrl) {
    try {
      const data = await callPiBridge(
        "/app/studio/editor/audio_pcm",
        { path: abs, rate, channels: all ? "all" : "mono" },
        45_000,
      );
      if (data?.noAudio) return c.json({ error: "no audio stream" }, 422);
      if (typeof data?.base64 === "string" && data.base64.length > 0) {
        return new Response(new Uint8Array(Buffer.from(data.base64, "base64")), {
          status: 200,
          headers: {
            "content-type": "application/octet-stream",
            "x-sample-rate": String(Number(data.sampleRate || rate)),
            "x-channels": String(Number(data.channels || (all ? 2 : 1))),
          },
        });
      }
    } catch {}
  }
  if (!getLocalFfmpegPath()) return c.json({ error: "PCM decode unavailable" }, 422);
  return next();
});

function readMergedGlobalAssets() {
  const candidates = Array.from(new Set([
    join(homedir(), ".media", "manifest.jsonl"),
    join(cfg.workspaceDir, ".media", "manifest.jsonl"),
  ]));
  const seen = new Set<string>();
  const out: Array<Record<string, unknown>> = [];
  for (const manifestPath of candidates) {
    if (!existsSync(manifestPath)) continue;
    try {
      for (const line of readFileSync(manifestPath, "utf8").split("\n")) {
        if (!line.trim()) continue;
        try {
          const r = JSON.parse(line);
          if (!r || !r.reusable) continue;
          const dedupKey = String(r.sha || r.id || line);
          if (seen.has(dedupKey)) continue;
          seen.add(dedupKey);
          out.push({ id: r.id, type: r.type, description: r.description, sha: r.sha, entity: r.entity });
        } catch {}
      }
    } catch {}
  }
  return out;
}
rootApp.get("/api/assets/global", (c) => c.json({ assets: readMergedGlobalAssets() }));

const studioApi = createStudioApi(adapter);

function forwardToStudioApi(rawReq: Request, mutateUrl?: (u: URL) => void): Promise<Response> {
  const u = new URL(rawReq.url, "http://127.0.0.1");
  if (u.pathname.startsWith("/api/")) u.pathname = u.pathname.slice(4);
  else if (u.pathname === "/api") u.pathname = "/";
  if (mutateUrl) mutateUrl(u);
  const method = rawReq.method.toUpperCase();
  const hasBody = method !== "GET" && method !== "HEAD" && rawReq.body != null;
  const init: RequestInit & { duplex?: "half" } = {
    method: rawReq.method,
    headers: rawReq.headers,
  };
  if (hasBody) {
    init.body = rawReq.body;
    init.duplex = "half";
  }
  const forwarded = new Request(u.toString(), init);
  return Promise.resolve(studioApi.fetch(forwarded));
}

rootApp.get("/api/projects/:id/preview/*", async (c, next) => {
  const u = new URL(c.req.url, "http://127.0.0.1");
  if (!u.searchParams.has("hf-proxy")) return next();
  if (getLocalFfmpegPath()) {
    try {
      const proxied = await forwardToStudioApi(c.req.raw);
      if (proxied.ok || proxied.status === 206 || proxied.status === 304) return proxied;
      if (proxied.status === 403) return proxied;
    } catch {}
  }
  const ext = extname(u.pathname).toLowerCase();
  if (!ext || NATIVE_HW_PREVIEW_EXTS.has(ext)) {
    return forwardToStudioApi(c.req.raw, (url) => {
      url.searchParams.delete("hf-proxy");
      url.searchParams.delete("hf-proxy-box");
      url.searchParams.delete("hf-proxy-light");
      url.searchParams.delete("hf-proxy-still");
    });
  }
  return next();
});

let cachedAndroidFonts: string[] | null = null;
rootApp.get("/api/fonts", async (c) => {
  const merged = new Set<string>();
  try {
    const upstreamRes = await forwardToStudioApi(c.req.raw);
    if (upstreamRes.ok) {
      const json = (await upstreamRes.json().catch(() => null)) as { fonts?: string[] } | null;
      if (Array.isArray(json?.fonts)) for (const f of json.fonts) merged.add(f);
    }
  } catch {}
  if (cfg.bridgeUrl) {
    try {
      if (!cachedAndroidFonts) {
        const data = await callPiBridge("/app/studio/editor/fonts", { action: "list" }, 8_000);
        cachedAndroidFonts = Array.isArray(data?.fonts) ? data.fonts.map(String) : [];
      }
      for (const f of cachedAndroidFonts) merged.add(f);
    } catch {}
  }
  return c.json({ fonts: Array.from(merged).sort((a, b) => a.localeCompare(b)) });
});

rootApp.get("/api/fonts/file", async (c, next) => {
  const family = c.req.query("family")?.trim();
  if (!family) return c.json({ error: "family parameter required" }, 400);
  try {
    const upstreamRes = await forwardToStudioApi(c.req.raw);
    if (upstreamRes.ok) return upstreamRes;
  } catch {}
  if (cfg.bridgeUrl) {
    try {
      const data = await callPiBridge("/app/studio/editor/fonts", { action: "file", family }, 8_000);
      if (typeof data?.base64 === "string" && data.base64.length > 0) {
        const format = String(data.format || "ttf").toLowerCase();
        const mimeType =
          format === "otf" ? "font/otf" : format === "woff2" ? "font/woff2" :
          format === "woff" ? "font/woff" : format === "ttc" ? "font/collection" : "font/ttf";
        const fileName = `${family.replace(/[^a-zA-Z0-9 -]/g, "")}.${format}`;
        return new Response(new Uint8Array(Buffer.from(data.base64, "base64")), {
          status: 200,
          headers: {
            "Content-Type": mimeType,
            "Content-Disposition": `attachment; filename="${fileName}"`,
            "Cache-Control": "public, max-age=86400",
          },
        });
      }
    } catch {}
  }
  return next();
});

rootApp.all("/api/*", (c) => forwardToStudioApi(c.req.raw));
rootApp.all("/api", (c) => forwardToStudioApi(c.req.raw));

const indexHtmlPath = join(cfg.studioDistDir, "index.html");
let cachedIndexHtml: string | null = null;
function renderIndexHtml(): string {
  if (!cachedIndexHtml) {
    let raw = readFileSync(indexHtmlPath, "utf8");
    const metaKey = cfg.studioKey ? `<meta name="${STUDIO_KEY_HEADER}" content="${cfg.studioKey}">` : "";
    const viewportMeta = `<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no, viewport-fit=cover">`;
    raw = raw.replace(/<meta\s+name="viewport"[^>]*>/i, "");
    raw = raw.replace(/<head([^>]*)>/i, `<head$1>\n${viewportMeta}\n${metaKey}`);
    cachedIndexHtml = raw;
  }
  return cachedIndexHtml;
}

rootApp.get("/*", (c) => {
  const reqPath = new URL(c.req.url, "http://127.0.0.1").pathname;
  if (reqPath === "/" || reqPath === "/index.html") return c.html(renderIndexHtml());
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
    headers: { "Content-Type": mime, "Cache-Control": immutable ? "public, max-age=31536000, immutable" : "no-cache" },
  });
});

if (cfg.initialProjectDir && existsSync(cfg.initialProjectDir)) registerProjectDir(cfg.initialProjectDir);
discoverWorkspaceProjects();

const server = serve({ fetch: rootApp.fetch, hostname: "127.0.0.1", port: cfg.port }, (info) => {
  const readyLine = JSON.stringify({
    ready: true,
    port: info.port,
    url: `http://127.0.0.1:${info.port}`,
    projects: discoverWorkspaceProjects().map((p) => ({ id: p.id, dir: p.dir, title: p.title })),
  });
  process.stdout.write(`${readyLine}\n`);
});

const shutdown = async () => {
  for (const list of watchedProjects.values()) for (const w of list) { try { w.close(); } catch {} }
  watchedProjects.clear();
  for (const pending of historyCache.values()) { try { const h = await pending; await h.close?.(); } catch {} }
  historyCache.clear();
  try { server.close(); } catch {}
  process.exit(0);
};
process.on("SIGTERM", shutdown);
process.on("SIGINT", shutdown);
