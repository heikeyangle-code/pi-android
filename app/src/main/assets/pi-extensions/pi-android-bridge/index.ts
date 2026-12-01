/**
 * Built-in Pi 1.7.0 extension (`builtin:pi-android-bridge`).
 *
 * 5 focused, non-bloated native Android media & GPU tools under `android_media`:
 *  - `media_library`  [direct]   MediaStore query, metadata inspect, keyframe extract, import/save
 *  - `video_compose`  [direct]   Media3 Transformer 1.11.1 timeline (multi-track PiP, overlays, audio mix, GLSL)
 *  - `web_browser`    [deferred] Persistent hardware WebView sessions (open, eval, extract, screenshot, network, cookies, close)
 *  - `web_render`     [deferred] Deterministic HTML/SVG/Canvas/WebGL or URL -> PNG/MP4 via WebView + MediaCodec
 *  - `shader_render`  [deferred] Android 13+ AGSL RuntimeShader + HardwareRenderer/MediaCodec (multi-input images)
 *
 * Detailed usage notes live in `namespace.instructions` (outside the main system prompt)
 * and deferred tools stay at 0 schema tokens until discovered via `tool_search`.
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
	loadInitialUsableCapabilities,
	waitForJob,
} from "./client.ts";

const MEDIA_NAMESPACE = {
	name: "android_media",
	aliases: ["media", "android"],
	description: "Native Android MediaStore, Media3 Transformer video editing, headless WebView browser, and AGSL/WebView GPU rendering.",
	instructions: [
		"Paths: workspace-relative paths, guest absolute paths (/root/...), or MediaStore content:// URIs all work.",
		"video_compose: supports clips[], videoTracks[] (PiP/split-screen with x/y/scale/alpha), audioTracks[], overlays[] (timed startMs/endMs text/image), glsl ({fragment, uniforms} with uTexSampler/uTime/uResolution/vTexSamplingCoord), and output ({path, width, height, layout, frameRate, bitrate, videoMime, audioMime, hdrMode, transmuxVideo, transmuxAudio, saveToGallery, album}).",
		"web_browser: persistent WebView sessions with VirtualDisplay hardware acceleration (real WebGL), shouldInterceptRequest network log, and app-scoped CookieManager.",
		"web_render: frame-accurate video via window.__renderAt(timeMs) stepped directly into MediaCodec.",
		"shader_render: Android 13+ AGSL RuntimeShader; auto-binds uResolution, uTime, uInput/uInputSize, and any named inputImages ({name: path}) + uniforms.",
	].join("\n"),
};

// ----------------------------------------------------------------- Schemas ----

const MediaLibraryParams = Type.Object({
	action: StringEnum(["list", "inspect", "frames", "import", "save"] as const),
	type: Type.Optional(StringEnum(["all", "video", "image", "audio"] as const)),
	query: Type.Optional(Type.String()),
	album: Type.Optional(Type.String()),
	limit: Type.Optional(Type.Number()),
	offset: Type.Optional(Type.Number()),
	source: Type.Optional(Type.String()),
	timestampsMs: Type.Optional(Type.Array(Type.Number())),
	intervalMs: Type.Optional(Type.Number({ description: "frames: auto-sample interval ms" })),
	exact: Type.Optional(Type.Boolean({ description: "frames: frame-exact decode (slower than keyframe)" })),
	maxWidth: Type.Optional(Type.Number()),
	outputDir: Type.Optional(Type.String()),
	format: Type.Optional(StringEnum(["jpg", "png"] as const)),
	uri: Type.Optional(Type.String()),
	destPath: Type.Optional(Type.String()),
	path: Type.Optional(Type.String()),
	displayName: Type.Optional(Type.String()),
});

const GlslSpec = Type.Object({
	fragment: Type.String({ description: "GLSL ES 1.00 fragment shader (uTexSampler, uTime, uResolution, vTexSamplingCoord)" }),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any())),
});

const ClipSpec = Type.Object({
	source: Type.String(),
	startMs: Type.Optional(Type.Number()),
	endMs: Type.Optional(Type.Number()),
	durationMs: Type.Optional(Type.Number()),
	frameRate: Type.Optional(Type.Number()),
	gapMs: Type.Optional(Type.Number()),
	speed: Type.Optional(Type.Number()),
	maintainPitch: Type.Optional(Type.Boolean()),
	flattenForSlowMotion: Type.Optional(Type.Boolean()),
	removeAudio: Type.Optional(Type.Boolean()),
	removeVideo: Type.Optional(Type.Boolean()),
	rotation: Type.Optional(Type.Number()),
	scale: Type.Optional(Type.Number()),
	crop: Type.Optional(Type.Array(Type.Number())),
	contrast: Type.Optional(Type.Number()),
	hue: Type.Optional(Type.Number()),
	saturation: Type.Optional(Type.Number()),
	lightness: Type.Optional(Type.Number()),
	grayscale: Type.Optional(Type.Boolean()),
	invert: Type.Optional(Type.Boolean()),
	gain: Type.Optional(Type.Number()),
	fadeInMs: Type.Optional(Type.Number()),
	glsl: Type.Optional(GlslSpec),
});

const VideoTrackSpec = Type.Object({
	source: Type.Optional(Type.String()),
	clips: Type.Optional(Type.Array(ClipSpec)),
	gapMs: Type.Optional(Type.Number()),
	loop: Type.Optional(Type.Boolean()),
	x: Type.Optional(Type.Number({ description: "PiP anchor x (-1..1)" })),
	y: Type.Optional(Type.Number({ description: "PiP anchor y (-1..1)" })),
	scale: Type.Optional(Type.Number({ description: "PiP scale (default 0.5)" })),
	alpha: Type.Optional(Type.Number({ description: "0..1" })),
	rotation: Type.Optional(Type.Number()),
});

const AudioTrackSpec = Type.Object({
	source: Type.String(),
	startMs: Type.Optional(Type.Number()),
	endMs: Type.Optional(Type.Number()),
	gapMs: Type.Optional(Type.Number()),
	loop: Type.Optional(Type.Boolean()),
	gain: Type.Optional(Type.Number()),
	fadeInMs: Type.Optional(Type.Number()),
});

const OverlaySpec = Type.Object({
	type: StringEnum(["text", "image"] as const),
	text: Type.Optional(Type.String()),
	source: Type.Optional(Type.String()),
	x: Type.Optional(Type.Number()),
	y: Type.Optional(Type.Number()),
	scale: Type.Optional(Type.Number()),
	alpha: Type.Optional(Type.Number()),
	rotation: Type.Optional(Type.Number()),
	color: Type.Optional(Type.String()),
	background: Type.Optional(Type.String()),
	sizePx: Type.Optional(Type.Number()),
	startMs: Type.Optional(Type.Number()),
	endMs: Type.Optional(Type.Number()),
});

const VideoComposeParams = Type.Object({
	clips: Type.Array(ClipSpec),
	videoTracks: Type.Optional(Type.Array(VideoTrackSpec, { description: "secondary video tracks for PiP/split-screen" })),
	audioTracks: Type.Optional(Type.Array(AudioTrackSpec)),
	overlays: Type.Optional(Type.Array(OverlaySpec)),
	glsl: Type.Optional(GlslSpec),
	output: Type.Optional(
		Type.Object({
			path: Type.Optional(Type.String()),
			width: Type.Optional(Type.Number()),
			height: Type.Optional(Type.Number()),
			layout: Type.Optional(StringEnum(["scale_to_fit", "scale_to_fit_with_crop", "stretch"] as const)),
			frameRate: Type.Optional(Type.Number()),
			bitrate: Type.Optional(Type.Number()),
			videoMime: Type.Optional(StringEnum(["h264", "hevc", "av1"] as const)),
			audioMime: Type.Optional(StringEnum(["aac", "opus"] as const)),
			hdrMode: Type.Optional(StringEnum(["keep", "tone_map_sdr"] as const)),
			transmuxVideo: Type.Optional(Type.Boolean()),
			transmuxAudio: Type.Optional(Type.Boolean()),
			saveToGallery: Type.Optional(Type.Boolean()),
			album: Type.Optional(Type.String()),
		}),
	),
});

const WebBrowserParams = Type.Object({
	action: StringEnum(["open", "eval", "extract", "screenshot", "network", "cookies", "close", "sessions"] as const),
	sessionId: Type.Optional(Type.String()),
	url: Type.Optional(Type.String()),
	script: Type.Optional(Type.String({ description: "eval: JS to run in page" })),
	selector: Type.Optional(Type.String({ description: "extract: optional root CSS selector" })),
	waitForSelector: Type.Optional(Type.String()),
	waitMs: Type.Optional(Type.Number()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	hardware: Type.Optional(Type.Boolean({ description: "default true (VirtualDisplay GPU / WebGL)" })),
	headers: Type.Optional(Type.Record(Type.String(), Type.String())),
	userAgent: Type.Optional(Type.String()),
	includeHtml: Type.Optional(Type.Boolean()),
	maxLinks: Type.Optional(Type.Number()),
	filter: Type.Optional(Type.String({ description: "network: URL substring filter" })),
	clear: Type.Optional(Type.Boolean({ description: "network/cookies: clear after/before" })),
	limit: Type.Optional(Type.Number()),
	set: Type.Optional(Type.Array(Type.Object({ url: Type.String(), cookie: Type.String() }))),
	cookies: Type.Optional(
		Type.Object({
			set: Type.Optional(Type.Array(Type.Object({ url: Type.String(), cookie: Type.String() }))),
			clear: Type.Optional(Type.Boolean()),
		}),
	),
	format: Type.Optional(StringEnum(["png", "jpg"] as const)),
	outputPath: Type.Optional(Type.String()),
});

const WebRenderParams = Type.Object({
	url: Type.Optional(Type.String()),
	html: Type.Optional(Type.String()),
	htmlPath: Type.Optional(Type.String()),
	mode: Type.Optional(StringEnum(["video", "image", "extract"] as const)),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	fps: Type.Optional(Type.Number()),
	durationMs: Type.Optional(Type.Number()),
	timeMs: Type.Optional(Type.Number()),
	waitMs: Type.Optional(Type.Number()),
	waitForSelector: Type.Optional(Type.String()),
	evalJs: Type.Optional(Type.String()),
	hardware: Type.Optional(Type.Boolean({ description: "default true (VirtualDisplay GPU / WebGL)" })),
	codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
	bitrate: Type.Optional(Type.Number()),
	format: Type.Optional(StringEnum(["mp4", "png", "jpg"] as const)),
	outputPath: Type.Optional(Type.String()),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

const ShaderRenderParams = Type.Object({
	agsl: Type.String({ description: "AGSL source (Android 13+); auto-binds uResolution, uTime, uInput, inputImages" }),
	mode: Type.Optional(StringEnum(["image", "video"] as const)),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	fps: Type.Optional(Type.Number()),
	durationMs: Type.Optional(Type.Number()),
	timeSec: Type.Optional(Type.Number()),
	codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
	bitrate: Type.Optional(Type.Number()),
	format: Type.Optional(StringEnum(["png", "jpg", "mp4"] as const)),
	inputImage: Type.Optional(Type.String()),
	inputImages: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "named shader image inputs {uniformName: path}" })),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any())),
	outputPath: Type.Optional(Type.String()),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

// ------------------------------------------------------------ Tool Helpers ----

function formatJsonResult(data: unknown): { text: string; truncated: boolean } {
	const raw = JSON.stringify(data, null, 2);
	const t = truncateHead(raw, { maxLines: DEFAULT_MAX_LINES, maxBytes: DEFAULT_MAX_BYTES });
	return { text: t.content, truncated: t.truncated };
}

interface ManagedTool {
	name: string;
	capability: "media_library" | "video_engine" | "gpu_renderer";
	exposure: "direct" | "deferred";
}

const MANAGED_TOOLS: ManagedTool[] = [
	{ name: "media_library", capability: "media_library", exposure: "direct" },
	{ name: "video_compose", capability: "video_engine", exposure: "direct" },
	{ name: "web_browser", capability: "gpu_renderer", exposure: "deferred" },
	{ name: "web_render", capability: "gpu_renderer", exposure: "deferred" },
	{ name: "shader_render", capability: "gpu_renderer", exposure: "deferred" },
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
		lines.push("- `media_library`: MediaStore list/inspect/frames/import/save.");
	}
	if (usable.has("video_engine")) {
		lines.push("- `video_compose`: Media3 Transformer hardware video editing, PiP videoTracks, timed overlays, audio mix & GLSL filters.");
	}
	if (usable.has("gpu_renderer")) {
		lines.push("- Deferred `android_media` tools (via `tool_search`): `web_browser` (persistent hardware WebView sessions, network log, CookieManager), `web_render` (HTML/WebGL -> MP4/PNG), `shader_render` (Android 13+ AGSL GPU shaders).");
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
	const initial = (await loadInitialUsableCapabilities()) ?? (await usableCapabilitySet()) ?? new Set<string>();

	pi.registerTool({
		name: "media_library",
		label: "Media Library",
		description: "Android MediaStore: list media, inspect metadata, extract keyframes (timestamps or intervalMs), import to workspace, or save to Gallery.",
		promptSnippet: "Query Android MediaStore, extract video keyframes, or save media to Gallery",
		promptGuidelines: [
			"Use media_library(action=\"frames\") to inspect video footage before editing.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("media_library"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaLibraryParams,
		async execute(_toolCallId, params: Static<typeof MediaLibraryParams>, signal) {
			const endpointMap: Record<typeof params.action, string> = {
				list: "/app/media/list",
				inspect: "/app/media/inspect",
				frames: "/app/media/frames",
				import: "/app/media/import",
				save: "/app/media/save",
			};
			const res = await bridgeCall(endpointMap[params.action], params as unknown as Record<string, unknown>, signal, 120_000);
			return { content: [{ type: "text", text: formatJsonResult(res).text }], details: res };
		},
	});

	pi.registerTool({
		name: "video_compose",
		label: "Video Compose",
		description: "Android Media3 Transformer hardware editor: clips, multi-track PiP videoTracks, audioTracks, timed overlays, custom GLSL filters, and MP4 export.",
		promptSnippet: "Compose, filter, and hardware-encode MP4 videos with Media3 Transformer",
		promptGuidelines: [
			"Use video_compose for hardware video editing and GLSL video filters instead of CPU ffmpeg.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		executionMode: "sequential",
		defaultActive: initial.has("video_engine"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: VideoComposeParams,
		async execute(_toolCallId, params: Static<typeof VideoComposeParams>, signal, onUpdate) {
			const started = await bridgeCall<JobStatus>("/app/video/compose", params as unknown as Record<string, unknown>, signal, 30_000);
			const done = await waitForJob(started.jobId, {
				signal,
				onProgress: (st) => {
					onUpdate?.({
						content: [{ type: "text", text: `Media3 ${st.stage}: ${st.progress}%` }],
						details: st as unknown as Record<string, unknown>,
					});
				},
			});
			const payload = done.output ?? (done as unknown as Record<string, unknown>);
			return { content: [{ type: "text", text: formatJsonResult(payload).text }], details: payload };
		},
	});

	pi.registerTool({
		name: "web_browser",
		label: "Headless WebView Browser",
		description: "Persistent hardware-accelerated Android WebView browser: open, eval JS, extract DOM/text/links, screenshot, inspect network requests, manage app CookieManager, close.",
		promptSnippet: "Control persistent headless Android WebView sessions with JS, network capture, and CookieManager",
		promptGuidelines: [
			"Use web_browser(action=\"open\") then eval/extract/network/screenshot, and call web_browser(action=\"close\") when done.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "deferred",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
		parameters: WebBrowserParams,
		async execute(_toolCallId, params: Static<typeof WebBrowserParams>, signal) {
			const endpointMap: Record<typeof params.action, string> = {
				open: "/app/browser/open",
				eval: "/app/browser/eval",
				extract: "/app/browser/extract",
				screenshot: "/app/browser/screenshot",
				network: "/app/browser/network",
				cookies: "/app/browser/cookies",
				close: "/app/browser/close",
				sessions: "/app/browser/sessions",
			};
			const res = await bridgeCall(endpointMap[params.action], params as unknown as Record<string, unknown>, signal, 60_000);
			return { content: [{ type: "text", text: formatJsonResult(res).text }], details: res };
		},
	});

	pi.registerTool({
		name: "web_render",
		label: "WebView Video/Image Render",
		description: "Deterministic offscreen WebView + MediaCodec renderer for HTML/SVG/Canvas/WebGL to MP4 or PNG (stepped via window.__renderAt(timeMs)).",
		promptSnippet: "Render HTML/SVG/Canvas/WebGL scenes to frame-accurate MP4 or PNG via WebView + MediaCodec",
		namespace: MEDIA_NAMESPACE,
		exposure: "deferred",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
		parameters: WebRenderParams,
		async execute(_toolCallId, params: Static<typeof WebRenderParams>, signal, onUpdate) {
			const started = await bridgeCall<JobStatus>("/app/render/web", params as unknown as Record<string, unknown>, signal, 30_000);
			const done = await waitForJob(started.jobId, {
				signal,
				onProgress: (st) => {
					onUpdate?.({
						content: [{ type: "text", text: `WebView render (${st.stage}): ${st.progress}%` }],
						details: st as unknown as Record<string, unknown>,
					});
				},
			});
			const payload = done.output ?? (done as unknown as Record<string, unknown>);
			return { content: [{ type: "text", text: formatJsonResult(payload).text }], details: payload };
		},
	});

	pi.registerTool({
		name: "shader_render",
		label: "AGSL Shader Render",
		description: "Android 13+ AGSL RuntimeShader GPU renderer to PNG/JPG/MP4; supports uResolution, uTime, uInput, multiple named inputImages, and custom uniforms.",
		promptSnippet: "Render GPU images or videos from AGSL RuntimeShader code (Android 13+)",
		namespace: MEDIA_NAMESPACE,
		exposure: "deferred",
		executionMode: "sequential",
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: ShaderRenderParams,
		async execute(_toolCallId, params: Static<typeof ShaderRenderParams>, signal, onUpdate) {
			const started = await bridgeCall<JobStatus>("/app/render/shader", params as unknown as Record<string, unknown>, signal, 30_000);
			const done = await waitForJob(started.jobId, {
				signal,
				onProgress: (st) => {
					onUpdate?.({
						content: [{ type: "text", text: `AGSL render (${st.stage}): ${st.progress}%` }],
						details: st as unknown as Record<string, unknown>,
					});
				},
			});
			const payload = done.output ?? (done as unknown as Record<string, unknown>);
			return { content: [{ type: "text", text: formatJsonResult(payload).text }], details: payload };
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
