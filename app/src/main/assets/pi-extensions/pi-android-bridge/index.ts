/**
 * Built-in Pi 1.8.0 extension (`builtin:pi-android-bridge`) — Media Engine v2.
 *
 * Replaces the bloated 1,800-line "mini Jianying" schema with 4 lean native tools,
 * dual-system `pimedia` CLI, and on-demand HyperFrames + Android Media skills via
 * Pi 1.8.0 `resources_discover`:
 *  - `media`           [direct]   MediaStore find/probe/frames/import/save + ImageDecoder image ops
 *  - `render`          [direct]   HyperFrames HTML native producer (check / still / preview / video)
 *  - `web_browser`     [deferred] Persistent hardware-accelerated Android WebView sessions
 *  - `android_shizuku` [deferred] Shizuku UserService ADB/Root shell
 *
 * When all capability groups are off in「设置 → 设备能力」, zero tools are active and
 * the `android_media` system prompt section is omitted (strictly 0 token overhead).
 */
import { StringEnum } from "@earendil-works/pi-ai";
import {
	DEFAULT_MAX_BYTES,
	DEFAULT_MAX_LINES,
	type ExtensionAPI,
	truncateHead,
} from "@earendil-works/pi-coding-agent";
import { type Static, Type } from "typebox";
import {
	bridgeCall,
	bridgeHealth,
	type JobStatus,
	loadInitialBridgeSnapshot,
	waitForJob,
} from "./client.ts";

const ANDROID_NAMESPACE = {
	name: "android_media",
	aliases: ["media", "android"],
	description: "Native Android MediaStore, HyperFrames hardware video renderer (Media3 + WebView), headless WebView browser, and Shizuku shell.",
	instructions: [
		"Write videos as standard HyperFrames HTML (`index.html` with `data-composition-id`, `data-width`, `data-height`, `data-fps`, `data-duration`, `class=\"clip\"`, `data-start`, `data-duration`) and render with `render` or `pimedia render` in bash.",
		"Use `media(action=\"image\")` (Android ImageDecoder) for HEIF/EXIF image resize/crop/convert instead of installing `sharp`.",
		"Load the `hyperframes` or `android-media` skills on demand for full authoring templates and CLI flags.",
	].join("\n"),
};

// ----------------------------------------------------------------- Schemas ----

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
	crop: Type.Optional(Type.Array(Type.Number(), { description: "image: [x, y, w, h] px" })),
	rotate: Type.Optional(Type.Number()),
	quality: Type.Optional(Type.Number()),
	format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const)),
});

const RenderParams = Type.Object({
	action: StringEnum(["check", "still", "preview", "video"] as const),
	project: Type.Optional(Type.String({ description: "HyperFrames project dir or index.html path" })),
	variables: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "override data-composition-variables" })),
	html: Type.Optional(Type.String({ description: "inline HyperFrames HTML" })),
	outputPath: Type.Optional(Type.String()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	fps: Type.Optional(Type.Number()),
	durationMs: Type.Optional(Type.Number()),
	timeMs: Type.Optional(Type.Number({ description: "still: timestamp in ms" })),
	codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
	bitrate: Type.Optional(Type.Number()),
	format: Type.Optional(StringEnum(["mp4", "png", "jpg"] as const)),
	verifyFrames: Type.Optional(Type.Number({ description: "auto-extract 1..8 verification frames" })),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

const WebBrowserParams = Type.Object({
	action: StringEnum(["open", "eval", "click", "type", "scroll", "extract", "screenshot", "pdf", "network", "cookies", "close", "sessions"] as const),
	sessionId: Type.Optional(Type.String()),
	url: Type.Optional(Type.String()),
	script: Type.Optional(Type.String()),
	selector: Type.Optional(Type.String()),
	text: Type.Optional(Type.String()),
	clearFirst: Type.Optional(Type.Boolean()),
	submit: Type.Optional(Type.Boolean()),
	x: Type.Optional(Type.Number()),
	y: Type.Optional(Type.Number()),
	deltaY: Type.Optional(Type.Number()),
	waitForSelector: Type.Optional(Type.String()),
	waitMs: Type.Optional(Type.Number()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	headers: Type.Optional(Type.Record(Type.String(), Type.String())),
	userAgent: Type.Optional(Type.String()),
	includeHtml: Type.Optional(Type.Boolean()),
	filter: Type.Optional(Type.String()),
	clear: Type.Optional(Type.Boolean()),
	limit: Type.Optional(Type.Number()),
	set: Type.Optional(Type.Array(Type.Object({ url: Type.String(), cookie: Type.String() }))),
	format: Type.Optional(StringEnum(["png", "jpg"] as const)),
	outputPath: Type.Optional(Type.String()),
});

const ShizukuParams = Type.Object({
	action: StringEnum(["status", "exec", "packages", "prop", "unbind"] as const),
	command: Type.Optional(Type.String()),
	cwd: Type.Optional(Type.String()),
	stdin: Type.Optional(Type.String()),
	env: Type.Optional(Type.Record(Type.String(), Type.String())),
	timeoutMs: Type.Optional(Type.Number()),
	maxOutputBytes: Type.Optional(Type.Number()),
	async: Type.Optional(Type.Boolean()),
	filter: Type.Optional(Type.String()),
	includeSystem: Type.Optional(Type.Boolean()),
	limit: Type.Optional(Type.Number()),
	key: Type.Optional(Type.String()),
});

// ------------------------------------------------------------ Tool Helpers ----

function formatJson(data: unknown): string {
	const raw = JSON.stringify(data, null, 2);
	return truncateHead(raw, { maxLines: DEFAULT_MAX_LINES, maxBytes: DEFAULT_MAX_BYTES }).content;
}

interface ManagedTool {
	name: string;
	capability: "media_library" | "video_engine" | "gpu_renderer" | "shizuku_shell";
	exposure: "direct" | "deferred";
}

const MANAGED_TOOLS: ManagedTool[] = [
	{ name: "media", capability: "media_library", exposure: "direct" },
	{ name: "render", capability: "video_engine", exposure: "direct" },
	{ name: "web_browser", capability: "gpu_renderer", exposure: "deferred" },
	{ name: "android_shizuku", capability: "shizuku_shell", exposure: "deferred" },
];

const MANAGED_NAMES = new Set(MANAGED_TOOLS.map((t) => t.name));

function syncActiveTools(pi: ExtensionAPI, usable: Set<string>): boolean {
	const desired = new Set<string>();
	for (const tool of MANAGED_TOOLS) {
		if (tool.exposure === "direct" && usable.has(tool.capability)) desired.add(tool.name);
	}
	try {
		const current = pi.getActiveTools();
		const currentManaged = current.filter((n) => MANAGED_NAMES.has(n));
		const unchanged =
			currentManaged.length === desired.size && currentManaged.every((n) => desired.has(n));
		if (!unchanged) {
			const rest = current.filter((n) => !MANAGED_NAMES.has(n));
			pi.setActiveTools([...rest, ...desired]);
		}
	} catch {
		// Host without dynamic setActiveTools: defaultActive already applied.
	}
	return usable.size > 0;
}

function buildGuidance(usable: Set<string>): string {
	const lines: string[] = [];
	if (usable.has("media_library")) {
		lines.push("- `media` (or `pimedia media` in bash): MediaStore find/probe/frames/import/save + native ImageDecoder `image` resize/crop/convert.");
	}
	if (usable.has("video_engine")) {
		lines.push("- `render` (or `pimedia render` in bash): Android-native HyperFrames HTML renderer (`check`, `still`, `preview`, `video`) with Media3 passthrough/hybrid & hardware WebView. Read the `hyperframes` skill before authoring.");
	}
	const deferred: string[] = [];
	if (usable.has("gpu_renderer")) deferred.push("`web_browser`");
	if (usable.has("shizuku_shell")) deferred.push("`android_shizuku`");
	if (deferred.length > 0) {
		lines.push(`- Deferred \`android_media\` tools (via \`tool_search\`): ${deferred.join(", ")}.`);
	}
	return lines.join("\n");
}

async function usableCapabilitySet(): Promise<Set<string> | null> {
	const health = await bridgeHealth();
	if (!health) return null;
	return new Set(health.capabilities.filter((c) => c.usable).map((c) => c.id));
}

// --------------------------------------------------------------- Extension ----

export default async function (pi: ExtensionAPI) {
	const snapshot = await loadInitialBridgeSnapshot();
	const initial = snapshot.usable ?? (await usableCapabilitySet()) ?? new Set<string>();

	// Expose bundled HyperFrames & Android Media skills on demand via Pi 1.8.0 resources_discover
	pi.on("resources_discover", async () => {
		if (snapshot.skillPaths.length === 0) return undefined;
		return { skillPaths: snapshot.skillPaths };
	});

	pi.registerTool({
		name: "media",
		label: "Media",
		description: "Android MediaStore & ImageDecoder: find media, probe metadata, extract frames, resize/crop/convert images, import to workspace, or save to Gallery.",
		promptSnippet: "Query Android MediaStore, extract video frames, process images, or save to Gallery",
		promptGuidelines: [
			"Use media(action=\"image\") for image resize/crop/convert instead of installing sharp.",
		],
		namespace: ANDROID_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("media_library"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaParams,
		async execute(_toolCallId, params: Static<typeof MediaParams>, signal) {
			const res = await bridgeCall(`/app/media/${params.action}`, params as unknown as Record<string, unknown>, signal, 120_000);
			return { content: [{ type: "text", text: formatJson(res) }], details: res };
		},
	});

	pi.registerTool({
		name: "render",
		label: "HyperFrames Render",
		description: "Render HyperFrames HTML compositions natively on Android hardware (Media3 passthrough/hybrid + GPU WebView + MediaCodec): check, still, preview, video.",
		promptSnippet: "Lint and hardware-render HyperFrames HTML compositions to MP4 or PNG",
		promptGuidelines: [
			"Write videos as HyperFrames HTML and run render(action=\"check\") then render(action=\"preview\") before final render(action=\"video\").",
		],
		namespace: ANDROID_NAMESPACE,
		exposure: "direct",
		executionMode: "sequential",
		defaultActive: initial.has("video_engine"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: RenderParams,
		async execute(_toolCallId, params: Static<typeof RenderParams>, signal, onUpdate) {
			if (params.action === "check") {
				const res = await bridgeCall("/app/render/check", params as unknown as Record<string, unknown>, signal, 30_000);
				return { content: [{ type: "text", text: formatJson(res) }], details: res };
			}
			const started = await bridgeCall<JobStatus>(`/app/render/${params.action}`, params as unknown as Record<string, unknown>, signal, 30_000);
			const done = await waitForJob(started.jobId, {
				signal,
				onProgress: (st) => {
					onUpdate?.({
						content: [{ type: "text", text: `Render ${st.stage}: ${st.progress}%` }],
						details: st as unknown as Record<string, unknown>,
					});
				},
			});
			const payload = done.output ?? (done as unknown as Record<string, unknown>);
			return { content: [{ type: "text", text: formatJson(payload) }], details: payload };
		},
	});

	pi.registerTool({
		name: "web_browser",
		label: "Headless WebView Browser",
		description: "Persistent hardware-accelerated Android WebView browser: open, eval, click, type, scroll, extract, screenshot, pdf, network, cookies, close.",
		promptSnippet: "Control persistent headless Android WebView sessions with JS, network capture, PDF, and CookieManager",
		namespace: ANDROID_NAMESPACE,
		exposure: "deferred",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
		parameters: WebBrowserParams,
		async execute(_toolCallId, params: Static<typeof WebBrowserParams>, signal) {
			const res = await bridgeCall(`/app/browser/${params.action}`, params as unknown as Record<string, unknown>, signal, 60_000);
			return { content: [{ type: "text", text: formatJson(res) }], details: res };
		},
	});

	pi.registerTool({
		name: "android_shizuku",
		label: "Shizuku Shell",
		description: "Run ADB/Root commands, query packages, or read system properties via Shizuku UserService.",
		promptSnippet: "Execute ADB/Root shell commands via Shizuku UserService",
		namespace: ANDROID_NAMESPACE,
		exposure: "deferred",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: true, openWorldHint: false },
		parameters: ShizukuParams,
		async execute(_toolCallId, params: Static<typeof ShizukuParams>, signal, onUpdate) {
			const res = await bridgeCall<Record<string, unknown>>(
				`/app/shizuku/${params.action}`,
				params as unknown as Record<string, unknown>,
				signal,
				60_000,
			);
			if (typeof res.jobId === "string" && res.status && res.status !== "completed") {
				const done = await waitForJob(res.jobId, {
					signal,
					onProgress: (st) => {
						onUpdate?.({
							content: [{ type: "text", text: `Shizuku ${st.stage}: ${st.progress}%` }],
							details: st as unknown as Record<string, unknown>,
						});
					},
				});
				const payload = done.output ?? (done as unknown as Record<string, unknown>);
				return { content: [{ type: "text", text: formatJson(payload) }], details: payload };
			}
			return { content: [{ type: "text", text: formatJson(res) }], details: res };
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
}
