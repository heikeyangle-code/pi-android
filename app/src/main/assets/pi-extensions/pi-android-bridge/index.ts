/**
 * Built-in Pi 1.8.0 extension (`builtin:pi-android-bridge`) — Media Engine v2.
 *
 * Uses official Pi 1.8.0 ExtensionAPI features with 0 cold-start bloat:
 *  - Zero-dependency JSON Schema 7 builder (avoids bundling ~150 KB of typebox into host.bundle.mjs)
 *  - 4 lean tools (`media`, `render` [direct]; `web_browser`, `android_shizuku` [deferred])
 *  - `outputSchema` + official Pi `ImageContent` inline image blocks for stills/frames/screenshots
 *  - Lightweight `renderCall` / `renderResult` custom tool cards (0 heavy TUI imports)
 *  - `ctx.ui.setStatus` live job progress + `/android-bridge` slash command with completions
 *  - `resources_discover` exposing the 7 explicit bundled SKILL.md paths
 *  - `session_shutdown` releasing headless browser sessions cleanly
 */
import {
	DEFAULT_MAX_BYTES,
	DEFAULT_MAX_LINES,
	type ExtensionAPI,
	truncateHead,
} from "@earendil-works/pi-coding-agent";
import {
	bridgeCall,
	bridgeHealth,
	type InlineImageContent,
	type JobStatus,
	loadInitialBridgeSnapshot,
	loadInlineImageWithReason,
	waitForJob,
} from "./client.ts";

// Zero-dependency JSON Schema 7 builder (TypeBox-compatible without bundling ~150 KB of typebox).
const OPTIONAL_SCHEMA = Symbol("pi.optional");
type JsonSchemaNode = Record<string, unknown> & { [OPTIONAL_SCHEMA]?: boolean };
type Static<_T> = Record<string, any>;

const StringEnum = (values: readonly string[], opts?: Record<string, unknown>): JsonSchemaNode => ({
	...(opts ?? {}),
	type: "string",
	enum: [...values],
});

const Type = {
	String: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}), type: "string" }),
	Number: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}), type: "number" }),
	Boolean: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}), type: "boolean" }),
	Any: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}) }),
	Array: (items: JsonSchemaNode, opts?: Record<string, unknown>): JsonSchemaNode => ({
		...(opts ?? {}),
		type: "array",
		items,
	}),
	Record: (_key: JsonSchemaNode, value: JsonSchemaNode, opts?: Record<string, unknown>): JsonSchemaNode => ({
		...(opts ?? {}),
		type: "object",
		additionalProperties: value,
	}),
	Optional: (schema: JsonSchemaNode): JsonSchemaNode => ({ ...schema, [OPTIONAL_SCHEMA]: true }),
	Object: (props: Record<string, JsonSchemaNode>, opts?: Record<string, unknown>): JsonSchemaNode => {
		const properties: Record<string, JsonSchemaNode> = {};
		const required: string[] = [];
		for (const [k, raw] of Object.entries(props)) {
			if (!raw?.[OPTIONAL_SCHEMA]) required.push(k);
			const clean: JsonSchemaNode = { ...raw };
			delete clean[OPTIONAL_SCHEMA];
			properties[k] = clean;
		}
		const out: JsonSchemaNode = { ...(opts ?? {}), type: "object", properties };
		if (required.length > 0) out.required = required;
		return out;
	},
};

const ANDROID_NAMESPACE = {
	name: "android_media",
	aliases: ["media", "android"],
	description: "Native Android MediaStore, HyperFrames hardware video renderer (Media3 + WebView), headless WebView browser, and Shizuku shell.",
	instructions: [
		"Write videos as standard HyperFrames HTML (`index.html` with `data-composition-id`, `data-width`, `data-height`, `data-fps`, `data-duration`, `class=\"clip\"`, `data-start`, `data-duration`) and render with `render` or `pimedia render` in bash.",
		"Use `media(action=\"image\")` (Android ImageDecoder) for HEIF/EXIF image resize/crop/convert instead of installing `sharp`.",
		"Load bundled skills (`hyperframes`, `hyperframes-registry`, `media-audio-sfx`, `slideshow`, `reverse-any-video`, `style-sampling`, `android-media`) on demand.",
	].join("\n"),
};

// ----------------------------------------------------------------- Schemas ----

const MediaOutputSchema = Type.Object(
	{
		path: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
		count: Type.Optional(Type.Number()),
		items: Type.Optional(Type.Array(Type.Any())),
		frames: Type.Optional(Type.Array(Type.Any())),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
	},
	{ additionalProperties: true },
);

const RenderOutputSchema = Type.Object(
	{
		mode: Type.Optional(Type.String()),
		renderPath: Type.Optional(Type.String()),
		zeroCopyGpu: Type.Optional(Type.Boolean()),
		hardware: Type.Optional(Type.Boolean()),
		path: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		fps: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		bytes: Type.Optional(Type.Number()),
		issues: Type.Optional(Type.Array(Type.Any())),
	},
	{ additionalProperties: true },
);

const WebOutputSchema = Type.Object(
	{
		sessionId: Type.Optional(Type.String()),
		url: Type.Optional(Type.String()),
		title: Type.Optional(Type.String()),
		path: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
	},
	{ additionalProperties: true },
);

const ShizukuOutputSchema = Type.Object(
	{
		exitCode: Type.Optional(Type.Number()),
		stdout: Type.Optional(Type.String()),
		stderr: Type.Optional(Type.String()),
		timedOut: Type.Optional(Type.Boolean()),
		packages: Type.Optional(Type.Array(Type.Any())),
		value: Type.Optional(Type.String()),
	},
	{ additionalProperties: true },
);

const MediaParams = Type.Object({
	action: StringEnum(["find", "probe", "frames", "contact_sheet", "image", "import", "save"] as const),
	type: Type.Optional(StringEnum(["all", "video", "image", "audio"] as const)),
	query: Type.Optional(Type.String()),
	album: Type.Optional(Type.String()),
	limit: Type.Optional(Type.Number()),
	offset: Type.Optional(Type.Number()),
	source: Type.Optional(Type.String()),
	uri: Type.Optional(Type.String()),
	path: Type.Optional(Type.String()),
	destPath: Type.Optional(Type.String()),
	outputPath: Type.Optional(Type.String()),
	outputDir: Type.Optional(Type.String()),
	displayName: Type.Optional(Type.String()),
	timestampsMs: Type.Optional(Type.Array(Type.Number())),
	intervalMs: Type.Optional(Type.Number()),
	exact: Type.Optional(Type.Boolean()),
	maxWidth: Type.Optional(Type.Number()),
	count: Type.Optional(Type.Number()),
	columns: Type.Optional(Type.Number()),
	cellWidth: Type.Optional(Type.Number()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	rotate: Type.Optional(Type.Number()),
	crop: Type.Optional(
		Type.Object({
			x: Type.Number(),
			y: Type.Number(),
			w: Type.Number(),
			h: Type.Number(),
		}),
	),
	format: Type.Optional(StringEnum(["jpg", "jpeg", "png", "webp"] as const)),
	quality: Type.Optional(Type.Number()),
	inlineImage: Type.Optional(Type.Boolean()),
});

const RenderParams = Type.Object({
	action: StringEnum(["check", "still", "preview", "video"] as const),
	project: Type.Optional(Type.String()),
	htmlPath: Type.Optional(Type.String()),
	html: Type.Optional(Type.String()),
	timeMs: Type.Optional(Type.Number()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	fps: Type.Optional(Type.Number()),
	durationMs: Type.Optional(Type.Number()),
	codec: Type.Optional(StringEnum(["h264", "hevc", "h265"] as const)),
	bitrate: Type.Optional(Type.Number()),
	format: Type.Optional(StringEnum(["mp4", "png", "jpg", "jpeg"] as const)),
	outputPath: Type.Optional(Type.String()),
	verifyFrames: Type.Optional(Type.Number()),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
	variables: Type.Optional(Type.Record(Type.String(), Type.Any())),
	inlineImage: Type.Optional(Type.Boolean()),
});

const WebBrowserParams = Type.Object({
	action: StringEnum([
		"open",
		"navigate",
		"eval",
		"click",
		"type",
		"scroll",
		"extract",
		"screenshot",
		"pdf",
		"network",
		"cookies",
		"close",
		"close_all",
		"list",
	] as const),
	sessionId: Type.Optional(Type.String()),
	url: Type.Optional(Type.String()),
	html: Type.Optional(Type.String()),
	script: Type.Optional(Type.String()),
	selector: Type.Optional(Type.String()),
	text: Type.Optional(Type.String()),
	x: Type.Optional(Type.Number()),
	y: Type.Optional(Type.Number()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	outputPath: Type.Optional(Type.String()),
	format: Type.Optional(StringEnum(["png", "jpg", "jpeg", "webp"] as const)),
	fullPage: Type.Optional(Type.Boolean()),
	headers: Type.Optional(Type.Record(Type.String(), Type.String())),
	inlineImage: Type.Optional(Type.Boolean()),
});

const ShizukuParams = Type.Object({
	action: StringEnum(["status", "exec", "packages", "getprop"] as const),
	command: Type.Optional(Type.String()),
	timeoutMs: Type.Optional(Type.Number()),
	cwd: Type.Optional(Type.String()),
	filter: Type.Optional(Type.String()),
	key: Type.Optional(Type.String()),
});

// ----------------------------------------------------------------- Helpers ----

const TOOL_CAPABILITY: Record<string, string> = {
	media: "media_library",
	render: "video_engine",
	web_browser: "gpu_renderer",
	android_shizuku: "shizuku_shell",
};

function formatJson(value: unknown): string {
	const raw = JSON.stringify(value, null, 2);
	const truncated = truncateHead(raw, { maxLines: DEFAULT_MAX_LINES, maxBytes: DEFAULT_MAX_BYTES });
	return truncated.truncated
		? `${truncated.content}\n\n[Output truncated: showing ${truncated.outputLines}/${truncated.totalLines} lines]`
		: truncated.content;
}

function formatBytesShort(bytes: unknown): string {
	if (typeof bytes !== "number" || !Number.isFinite(bytes) || bytes <= 0) return "";
	if (bytes < 1024) return `${bytes} B`;
	if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
	return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

function textComponent(lines: string[]) {
	return {
		render: () => lines,
		invalidate() {},
	};
}

async function usableCapabilitySet(signal?: AbortSignal): Promise<Set<string> | null> {
	const health = await bridgeHealth(signal);
	if (!health || !Array.isArray(health.capabilities)) return null;
	const usable = new Set<string>();
	for (const cap of health.capabilities) {
		if (cap && cap.usable) usable.add(cap.id);
	}
	return usable;
}

function syncActiveTools(pi: ExtensionAPI, usable: Set<string>): boolean {
	const current = pi.getActiveTools();
	const next = new Set(current);
	let anyActive = false;
	for (const [toolName, capId] of Object.entries(TOOL_CAPABILITY)) {
		if (usable.has(capId)) {
			next.add(toolName);
			anyActive = true;
		} else {
			next.delete(toolName);
		}
	}
	if (next.size !== current.length || current.some((name) => !next.has(name))) {
		pi.setActiveTools(Array.from(next));
	}
	return anyActive;
}

function buildGuidance(usable: Set<string>): string {
	const lines: string[] = [];
	if (usable.has("media_library")) {
		lines.push("- `media`: Android MediaStore find/probe/frames/contact_sheet/import/save + native ImageDecoder `image` resize/crop/convert.");
	}
	if (usable.has("video_engine")) {
		lines.push("- `render` & `pimedia` CLI: HyperFrames HTML hardware renderer (`check` / `still` / `preview` / `video`), 456-item registry (`pimedia catalog` / `pimedia add`), native `data-color-grading` (`pimedia media-use resolve` / `pimedia media-treatment`), and 20 offline SFX (`pimedia sfx`).");
	}
	if (usable.has("gpu_renderer")) {
		lines.push("- `web_browser`: Persistent hardware-accelerated Android WebView browser.");
	}
	if (usable.has("shizuku_shell")) {
		lines.push("- `android_shizuku`: ADB/Root shell via Shizuku UserService.");
	}
	return lines.join("\n");
}

// --------------------------------------------------------------- Extension ----

export default async function (pi: ExtensionAPI) {
	const snapshot = await loadInitialBridgeSnapshot();
	const initial = snapshot.usable ?? (await usableCapabilitySet()) ?? new Set<string>();

	// Expose explicit bundled SKILL.md paths via Pi 1.8.0 resources_discover (0 recursive PRoot crawl)
	pi.on("resources_discover", async () => {
		if (snapshot.skillPaths.length === 0) return undefined;
		return { skillPaths: snapshot.skillPaths };
	});

	pi.registerTool({
		name: "media",
		label: "Media",
		description: "Android MediaStore & ImageDecoder: find media, probe metadata, extract frames or contact sheets, resize/crop/convert images, import to workspace, or save to Gallery.",
		promptSnippet: "Query Android MediaStore, extract video frames/contact sheets, process images, or save to Gallery",
		promptGuidelines: [
			"Use media(action=\"image\") for image resize/crop/convert instead of installing sharp.",
		],
		namespace: ANDROID_NAMESPACE,
		exposure: initial.has("media_library") ? "direct" : "hidden",
		executionMode: "parallel",
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaParams as any,
		outputSchema: MediaOutputSchema as any,
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "…";
			const target = args?.source ?? args?.path ?? args?.uri ?? args?.query ?? args?.album ?? args?.type ?? "";
			const line = `${theme.bold("media")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 60))}` : ""}`;
			return textComponent([line]);
		},
		renderResult(result, _opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", "ok");
			if (Array.isArray(d.frames)) {
				summary = theme.fg("success", `Extracted ${d.frames.length} frame(s)`);
			} else if (Array.isArray(d.items)) {
				summary = theme.fg("muted", `${d.items.length} media item(s)`);
			} else if (d.path) {
				const dim = d.width && d.height ? ` (${d.width}x${d.height})` : "";
				summary = theme.fg("success", `${d.path}${dim} ${formatBytesShort(d.bytes)}`.trim());
			} else if (d.displayName && d.location) {
				summary = theme.fg("success", `Saved ${d.displayName} → ${d.location}`);
			}
			return textComponent([summary]);
		},
		async execute(_toolCallId, params: Static<typeof MediaParams>, signal) {
			const res = await bridgeCall<Record<string, unknown>>(
				`/app/media/${params.action}`,
				params as unknown as Record<string, unknown>,
				signal,
				60_000,
			);
			const content: Array<{ type: "text"; text: string } | InlineImageContent> = [
				{ type: "text", text: formatJson(res) },
			];
			const wantInline = params.inlineImage !== false;
			if (wantInline && (params.action === "contact_sheet" || params.action === "image")) {
				const p = typeof res.path === "string" ? res.path : undefined;
				const loaded = await loadInlineImageWithReason(p);
				if (loaded.image) content.push(loaded.image);
			} else if (wantInline && params.action === "frames" && Array.isArray(res.frames)) {
				for (const f of (res.frames as Array<Record<string, unknown>>).slice(0, 4)) {
					const p = typeof f?.path === "string" ? f.path : undefined;
					const loaded = await loadInlineImageWithReason(p, 1024 * 1024);
					if (loaded.image) content.push(loaded.image);
				}
			}
			return { content, details: res };
		},
	});

	pi.registerTool({
		name: "render",
		label: "HyperFrames Render",
		description: "Android-native HyperFrames HTML producer: check/lint project, render still frame (inline preview), render fast preview MP4, or render full hardware MP4 (Media3 passthrough / hybrid / zero-copy GPU WebView + MediaCodec).",
		promptSnippet: "Check, preview, or hardware-render HyperFrames HTML videos natively on Android",
		promptGuidelines: [
			"Run action='check' before action='video' to catch missing attributes or invalid paths.",
			"Use action='still' or action='preview' to inspect frames before full export.",
		],
		namespace: ANDROID_NAMESPACE,
		exposure: initial.has("video_engine") ? "direct" : "hidden",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: RenderParams as any,
		outputSchema: RenderOutputSchema as any,
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "video";
			const target = args?.project ?? args?.htmlPath ?? (args?.html ? "<inline html>" : "");
			const dim = args?.width && args?.height ? ` ${args.width}x${args.height}` : "";
			const line = `${theme.bold("render")} ${theme.fg("accent", action)}${dim}${target ? ` ${theme.fg("muted", String(target).slice(0, 60))}` : ""}`;
			return textComponent([line]);
		},
		renderResult(result, _opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			if (Array.isArray(d.issues)) {
				const errs = (d.issues as Array<Record<string, unknown>>).filter((x) => x?.severity === "error").length;
				const status = errs > 0 ? theme.fg("error", `${errs} error(s)`) : theme.fg("success", `OK (${d.renderPath ?? "html"})`);
				return textComponent([status]);
			}
			const path = typeof d.path === "string" ? d.path : "";
			const dim = d.width && d.height ? `${d.width}x${d.height}` : "";
			const mode = d.zeroCopyGpu ? "GPU zero-copy" : d.renderPath ? String(d.renderPath) : d.mode ? String(d.mode) : "done";
			const summary = `${mode}${dim ? ` · ${dim}` : ""}${d.bytes ? ` · ${formatBytesShort(d.bytes)}` : ""}${path ? ` → ${path}` : ""}`;
			return textComponent([theme.fg("success", summary)]);
		},
		async execute(_toolCallId, params: Static<typeof RenderParams>, signal, onUpdate, ctx) {
			if (params.action === "check") {
				const res = await bridgeCall("/app/render/check", params as unknown as Record<string, unknown>, signal, 30_000);
				return { content: [{ type: "text", text: formatJson(res) }], details: res };
			}
			const started = await bridgeCall<JobStatus>(`/app/render/${params.action}`, params as unknown as Record<string, unknown>, signal, 30_000);
			try {
				const done = await waitForJob(started.jobId, {
					signal,
					onProgress: (st) => {
						ctx?.ui?.setStatus("android_media", `Render ${st.stage}: ${st.progress}%`);
						onUpdate?.({
							content: [{ type: "text", text: `Render ${st.stage}: ${st.progress}%` }],
							details: st as unknown as Record<string, unknown>,
						});
					},
				});
				const payload = (done.output ?? (done as unknown as Record<string, unknown>)) as Record<string, unknown>;
				const content: Array<{ type: "text"; text: string } | InlineImageContent> = [
					{ type: "text", text: formatJson(payload) },
				];
				if (params.action === "still" && params.inlineImage !== false) {
					const loaded = await loadInlineImageWithReason(typeof payload.path === "string" ? payload.path : undefined);
					if (loaded.image) content.push(loaded.image);
				}
				return { content, details: payload };
			} finally {
				ctx?.ui?.setStatus("android_media", undefined);
			}
		},
	});

	pi.registerTool({
		name: "web_browser",
		label: "Headless WebView Browser",
		description: "Persistent hardware-accelerated Android WebView browser: open, eval, click, type, scroll, extract, screenshot, pdf, network, cookies, close.",
		promptSnippet: "Control persistent headless Android WebView sessions with JS, network capture, PDF, and CookieManager",
		namespace: ANDROID_NAMESPACE,
		exposure: initial.has("gpu_renderer") ? "deferred" : "hidden",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
		parameters: WebBrowserParams as any,
		outputSchema: WebOutputSchema as any,
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "…";
			const target = args?.url ?? args?.selector ?? args?.sessionId ?? "";
			return textComponent([`${theme.bold("web_browser")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 60))}` : ""}`]);
		},
		renderResult(result, _opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			const summary = d.path
				? `${d.path} ${formatBytesShort(d.bytes)}`.trim()
				: d.title
					? `${d.title} (${d.url ?? ""})`
					: d.sessionId
						? `session ${d.sessionId}`
						: "ok";
			return textComponent([theme.fg("success", summary)]);
		},
		async execute(_toolCallId, params: Static<typeof WebBrowserParams>, signal) {
			const res = await bridgeCall<Record<string, unknown>>(
				`/app/browser/${params.action}`,
				params as unknown as Record<string, unknown>,
				signal,
				60_000,
			);
			const content: Array<{ type: "text"; text: string } | InlineImageContent> = [
				{ type: "text", text: formatJson(res) },
			];
			if (params.action === "screenshot" && params.inlineImage !== false) {
				const loaded = await loadInlineImageWithReason(typeof res.path === "string" ? res.path : undefined);
				if (loaded.image) content.push(loaded.image);
			}
			return { content, details: res };
		},
	});

	pi.registerTool({
		name: "android_shizuku",
		label: "Shizuku Shell",
		description: "Run ADB/Root commands, query packages, or read system properties via Shizuku UserService.",
		promptSnippet: "Execute ADB/Root shell commands via Shizuku UserService",
		namespace: ANDROID_NAMESPACE,
		exposure: initial.has("shizuku_shell") ? "deferred" : "hidden",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: true, openWorldHint: false },
		parameters: ShizukuParams as any,
		outputSchema: ShizukuOutputSchema as any,
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "exec";
			const target = args?.command ?? args?.key ?? args?.filter ?? "";
			return textComponent([`${theme.bold("android_shizuku")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 60))}` : ""}`]);
		},
		renderResult(result, _opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			if (typeof d.exitCode === "number") {
				const color = d.exitCode === 0 ? "success" : "error";
				return textComponent([theme.fg(color, `exit=${d.exitCode}${d.timedOut ? " (timeout)" : ""}`)]);
			}
			return textComponent([theme.fg("muted", "ok")]);
		},
		async execute(_toolCallId, params: Static<typeof ShizukuParams>, signal, onUpdate, ctx) {
			const res = await bridgeCall<Record<string, unknown>>(
				`/app/shizuku/${params.action}`,
				params as unknown as Record<string, unknown>,
				signal,
				60_000,
			);
			if (typeof res.jobId === "string" && res.status && res.status !== "completed") {
				try {
					const done = await waitForJob(res.jobId, {
						signal,
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `Shizuku (${st.stage}): ${st.progress}%`);
							onUpdate?.({
								content: [{ type: "text", text: `Shizuku ${st.stage}: ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					const payload = done.output ?? (done as unknown as Record<string, unknown>);
					return { content: [{ type: "text", text: formatJson(payload) }], details: payload };
				} finally {
					ctx?.ui?.setStatus("android_media", undefined);
				}
			}
			return { content: [{ type: "text", text: formatJson(res) }], details: res };
		},
	});

	// Interactive slash command for inspecting/managing the native Android bridge
	pi.registerCommand("android-bridge", {
		description: "Inspect Android native bridge status, active render jobs, or close headless browsers",
		getArgumentCompletions(prefix) {
			const subs = [
				{ value: "status", label: "status", description: "Show Android bridge capabilities & health" },
				{ value: "jobs", label: "jobs", description: "List recent/active background render & Shizuku jobs" },
				{ value: "cancel", label: "cancel <jobId>", description: "Cancel a running background job" },
				{ value: "close-browsers", label: "close-browsers", description: "Close all headless WebView sessions" },
			];
			const p = prefix.trim().toLowerCase();
			return p ? subs.filter((s) => s.value.startsWith(p)) : subs;
		},
		async handler(args, ctx) {
			const parts = args.trim().split(/\s+/).filter(Boolean);
			const sub = (parts[0] || "status").toLowerCase();
			try {
				if (sub === "status") {
					const h = await bridgeHealth();
					if (!h) {
						ctx.ui.notify("Android Bridge 未响应。", "warning");
						return;
					}
					const active = h.capabilities.filter((c) => c.usable).map((c) => c.id).join(", ") || "none";
					ctx.ui.notify(`Android Bridge v${h.version} (SDK ${h.sdkInt}) · usable: ${active}`, "info");
				} else if (sub === "jobs") {
					const res = await bridgeCall<{ jobs?: JobStatus[] }>("/app/jobs/list", {});
					const list = res.jobs ?? [];
					ctx.ui.notify(
						list.length === 0
							? "当前没有后台媒体任务。"
							: list.slice(0, 6).map((j) => `${j.jobId} [${j.status} ${j.progress}% ${j.stage}]`).join("\n"),
						"info",
					);
				} else if (sub === "cancel" && parts[1]) {
					await bridgeCall("/app/jobs/cancel", { jobId: parts[1] });
					ctx.ui.notify(`已取消任务 ${parts[1]}`, "info");
				} else if (sub === "close-browsers") {
					await bridgeCall("/app/browser/close_all", {});
					ctx.ui.notify("已关闭全部无头 WebView 会话。", "info");
				} else {
					ctx.ui.notify("用法: /android-bridge <status|jobs|cancel <jobId>|close-browsers>", "info");
				}
			} catch (err) {
				ctx.ui.notify(`Android Bridge 错误: ${err instanceof Error ? err.message : String(err)}`, "error");
			}
		},
	});

	pi.on("before_agent_start", async (event) => {
		const live = await usableCapabilitySet();
		const usable = live ?? new Set<string>();
		const hasAny = syncActiveTools(pi, usable);
		const sections = (event as { systemPromptOptions?: { sections?: Record<string, string> } })
			.systemPromptOptions?.sections;
		if (!hasAny || live === null) {
			if (sections && "android_media" in sections) delete sections.android_media;
			return undefined;
		}
		const guidance = buildGuidance(usable);
		if (sections) {
			sections.android_media = guidance;
			return undefined;
		}
		if (event.systemPrompt.includes("## Android Media Engine")) return undefined;
		return { systemPrompt: `${event.systemPrompt}\n\n## Android Media Engine\n${guidance}` };
	});

	pi.on("session_shutdown", async () => {
		await bridgeCall("/app/browser/close_all", {}, undefined, 3_000).catch(() => {});
	});
}
