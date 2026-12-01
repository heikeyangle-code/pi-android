/**
 * Built-in Pi 1.7.0 extension (`builtin:pi-android-bridge`).
 *
 * Thin bridge exposing 4 focused Android native media & GPU rendering tools:
 *  - `media_library`  (MediaStore + keyframe extraction + Gallery export)       [direct]
 *  - `video_compose`  (Media3 Transformer + custom GLSL GlEffect)               [direct]
 *  - `web_render`     (Offscreen WebView + MediaCodec deterministic renderer)   [deferred]
 *  - `shader_render`  (Android 13+ AGSL RuntimeShader + HardwareRenderer/Codec) [deferred]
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
import { type Static, type TSchema, Type } from "typebox";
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
	description: "Native Android MediaStore, Media3 Transformer video editing, WebView & AGSL GPU rendering.",
};

// ----------------------------------------------------------------- Schemas ----

const MediaLibraryParams = Type.Object({
	action: StringEnum(["list", "inspect", "frames", "import", "save"] as const, {
		description: "list | inspect | frames | import | save",
	}),
	type: Type.Optional(StringEnum(["all", "video", "image", "audio"] as const, { description: "list: filter type" })),
	query: Type.Optional(Type.String({ description: "list: filename substring" })),
	album: Type.Optional(Type.String({ description: "list/save: album folder name" })),
	limit: Type.Optional(Type.Number({ description: "list: max rows (default 40)" })),
	offset: Type.Optional(Type.Number({ description: "list: pagination offset" })),
	source: Type.Optional(Type.String({ description: "inspect/frames: workspace path or content:// URI" })),
	timestampsMs: Type.Optional(Type.Array(Type.Number(), { description: "frames: timestamps in ms (<=16)" })),
	maxWidth: Type.Optional(Type.Number({ description: "frames: max width px (default 720)" })),
	outputDir: Type.Optional(Type.String({ description: "frames: workspace output directory" })),
	format: Type.Optional(StringEnum(["jpg", "png"] as const, { description: "frames: image format" })),
	uri: Type.Optional(Type.String({ description: "import: MediaStore content:// URI" })),
	destPath: Type.Optional(Type.String({ description: "import: target workspace path" })),
	path: Type.Optional(Type.String({ description: "save: workspace file path to publish to Gallery" })),
	displayName: Type.Optional(Type.String({ description: "save: output filename" })),
});

const GlslSpec = Type.Object({
	fragment: Type.String({
		description: "GLSL ES 1.00 fragment shader; uniforms uTexSampler, uTime, uResolution and varying vTexSamplingCoord",
	}),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "extra float or float[] uniforms" })),
});

const ClipSpec = Type.Object({
	source: Type.String({ description: "workspace path or MediaStore content:// URI" }),
	startMs: Type.Optional(Type.Number({ description: "trim start ms" })),
	endMs: Type.Optional(Type.Number({ description: "trim end ms" })),
	durationMs: Type.Optional(Type.Number({ description: "still-image clip duration ms" })),
	frameRate: Type.Optional(Type.Number({ description: "target fps for image clip" })),
	gapMs: Type.Optional(Type.Number({ description: "leading gap before clip in ms" })),
	speed: Type.Optional(Type.Number({ description: "playback speed 0.1..16 (default 1)" })),
	maintainPitch: Type.Optional(Type.Boolean({ description: "keep audio pitch on speed change (default true)" })),
	flattenForSlowMotion: Type.Optional(Type.Boolean()),
	removeAudio: Type.Optional(Type.Boolean()),
	removeVideo: Type.Optional(Type.Boolean()),
	rotation: Type.Optional(Type.Number({ description: "degrees CCW" })),
	scale: Type.Optional(Type.Number({ description: "scale factor" })),
	crop: Type.Optional(Type.Array(Type.Number(), { description: "NDC [left, right, bottom, top] in -1..1" })),
	contrast: Type.Optional(Type.Number({ description: "-1..1" })),
	hue: Type.Optional(Type.Number({ description: "degrees" })),
	saturation: Type.Optional(Type.Number({ description: "-100..100" })),
	lightness: Type.Optional(Type.Number({ description: "-100..100" })),
	grayscale: Type.Optional(Type.Boolean()),
	invert: Type.Optional(Type.Boolean()),
	gain: Type.Optional(Type.Number({ description: "audio gain 0..4" })),
	glsl: Type.Optional(GlslSpec),
});

const AudioTrackSpec = Type.Object({
	source: Type.String({ description: "audio file path or content:// URI" }),
	startMs: Type.Optional(Type.Number()),
	endMs: Type.Optional(Type.Number()),
	gapMs: Type.Optional(Type.Number({ description: "leading delay before track starts in ms" })),
	loop: Type.Optional(Type.Boolean()),
	gain: Type.Optional(Type.Number({ description: "0..4" })),
});

const OverlaySpec = Type.Object({
	type: StringEnum(["text", "image"] as const),
	text: Type.Optional(Type.String({ description: "text overlay content" })),
	source: Type.Optional(Type.String({ description: "image overlay path" })),
	x: Type.Optional(Type.Number({ description: "anchor x (-1..1, default 0)" })),
	y: Type.Optional(Type.Number({ description: "anchor y (-1..1, default 0)" })),
	scale: Type.Optional(Type.Number({ description: "default 1" })),
	alpha: Type.Optional(Type.Number({ description: "0..1" })),
	rotation: Type.Optional(Type.Number({ description: "degrees" })),
	color: Type.Optional(Type.String({ description: "text color hex, e.g. #FFFFFF" })),
	background: Type.Optional(Type.String({ description: "text background hex, e.g. #99000000" })),
	sizePx: Type.Optional(Type.Number({ description: "text size px (default 48)" })),
	startMs: Type.Optional(Type.Number({ description: "optional show start ms" })),
	endMs: Type.Optional(Type.Number({ description: "optional show end ms" })),
});

const VideoComposeParams = Type.Object({
	clips: Type.Array(ClipSpec, { description: "ordered video/image clips to concat" }),
	audioTracks: Type.Optional(Type.Array(AudioTrackSpec, { description: "additional mixed audio tracks" })),
	overlays: Type.Optional(Type.Array(OverlaySpec, { description: "GPU text/image overlays" })),
	glsl: Type.Optional(GlslSpec),
	output: Type.Optional(
		Type.Object({
			path: Type.Optional(Type.String({ description: "workspace output .mp4 path" })),
			width: Type.Optional(Type.Number()),
			height: Type.Optional(Type.Number()),
			layout: Type.Optional(StringEnum(["scale_to_fit", "scale_to_fit_with_crop", "stretch"] as const)),
			videoMime: Type.Optional(StringEnum(["h264", "hevc", "av1"] as const)),
			bitrate: Type.Optional(Type.Number({ description: "target video bps" })),
			transmuxVideo: Type.Optional(Type.Boolean()),
			transmuxAudio: Type.Optional(Type.Boolean()),
			audioMime: Type.Optional(StringEnum(["aac"] as const)),
			hdrMode: Type.Optional(StringEnum(["keep", "tone_map_sdr"] as const)),
			saveToGallery: Type.Optional(Type.Boolean()),
			album: Type.Optional(Type.String()),
		}),
	),
});

const WebRenderParams = Type.Object({
	url: Type.Optional(Type.String({ description: "http(s) URL for headless WebView browsing/extraction/capture" })),
	html: Type.Optional(Type.String({ description: "inline HTML document" })),
	htmlPath: Type.Optional(Type.String({ description: "workspace .html file path" })),
	mode: Type.Optional(StringEnum(["extract", "image", "video"] as const, { description: "default extract for url, video for html" })),
	width: Type.Optional(Type.Number({ description: "viewport px" })),
	height: Type.Optional(Type.Number({ description: "viewport px" })),
	waitMs: Type.Optional(Type.Number({ description: "extra settle ms after load (0..15000)" })),
	waitForSelector: Type.Optional(Type.String({ description: "CSS selector to wait for before extract/capture" })),
	evalJs: Type.Optional(Type.String({ description: "JS expression evaluated after page settle" })),
	includeHtml: Type.Optional(Type.Boolean({ description: "extract: include rendered outerHTML" })),
	headers: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "extra HTTP headers for url" })),
	userAgent: Type.Optional(Type.String({ description: "custom User-Agent" })),
	cookies: Type.Optional(
		Type.Object({
			set: Type.Optional(Type.Array(Type.Object({ url: Type.String(), cookie: Type.String() }))),
			get: Type.Optional(Type.Boolean({ description: "return app-scoped WebView cookies for final URL" })),
			clear: Type.Optional(Type.Boolean({ description: "clear app-scoped WebView cookies before load" })),
		}),
	),
	fps: Type.Optional(Type.Number({ description: "video fps 1..60 (default 30)" })),
	durationMs: Type.Optional(Type.Number({ description: "video duration ms (default 3000)" })),
	timeMs: Type.Optional(Type.Number({ description: "image mode timestamp ms" })),
	bitrate: Type.Optional(Type.Number({ description: "bps (default 8000000)" })),
	format: Type.Optional(StringEnum(["mp4", "png", "jpg"] as const)),
	outputPath: Type.Optional(Type.String({ description: "workspace output path (optional screenshot in extract mode)" })),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

const ShaderRenderParams = Type.Object({
	agsl: Type.String({
		description: "AGSL shader source (Android 13+); auto-binds uResolution, uTime, and optional uInput/uInputSize",
	}),
	mode: Type.Optional(StringEnum(["image", "video"] as const, { description: "default image" })),
	width: Type.Optional(Type.Number({ description: "px (default 1080)" })),
	height: Type.Optional(Type.Number({ description: "px (default 1920)" })),
	fps: Type.Optional(Type.Number({ description: "video fps 1..60 (default 30)" })),
	durationMs: Type.Optional(Type.Number({ description: "video duration ms (default 3000)" })),
	timeSec: Type.Optional(Type.Number({ description: "image mode uTime seconds" })),
	bitrate: Type.Optional(Type.Number({ description: "bps (default 8000000)" })),
	format: Type.Optional(StringEnum(["png", "jpg", "mp4"] as const)),
	inputImage: Type.Optional(Type.String({ description: "optional workspace image bound to shader uInput" })),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "extra float or float[] uniforms" })),
	outputPath: Type.Optional(Type.String({ description: "workspace output path" })),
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
	{ name: "web_render", capability: "gpu_renderer", exposure: "deferred" },
	{ name: "shader_render", capability: "gpu_renderer", exposure: "deferred" },
];

const MANAGED_NAMES = new Set(MANAGED_TOOLS.map((t) => t.name));

function shouldBeActive(tool: ManagedTool, usable: Set<string>): boolean {
	return tool.exposure === "direct" && usable.has(tool.capability);
}

function syncActiveTools(pi: ExtensionAPI, usable: Set<string>): boolean {
	const desired = new Set<string>();
	for (const tool of MANAGED_TOOLS) {
		if (shouldBeActive(tool, usable)) desired.add(tool.name);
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
		lines.push("- `media_library`: query Android MediaStore (`list`), inspect metadata (`inspect`), extract keyframes (`frames`), copy into workspace (`import`), or publish outputs to Gallery (`save`).");
	}
	if (usable.has("video_engine")) {
		lines.push("- `video_compose`: hardware-accelerated Media3 Transformer timeline (trim/concat clips, still-to-video, overlays, audio mixing, custom GLSL ES 1.00 filters).");
	}
	if (usable.has("gpu_renderer")) {
		lines.push("- Deferred WebView/GPU tools (`tool_search` namespace `android_media`): `web_render` (headless WebView URL extraction, JS eval, app-scoped CookieManager, & HTML/SVG/WebGL → PNG/MP4) and `shader_render` (Android 13+ AGSL `RuntimeShader` → PNG/MP4).");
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
		description: "Android MediaStore: list photos/videos/audio, inspect metadata, extract video keyframes, import to workspace, or save to Gallery.",
		promptSnippet: "Query Android MediaStore, extract video keyframes, or save media to Gallery",
		promptGuidelines: [
			"Use media_library(action=\"frames\") before editing unfamiliar video clips so you can inspect keyframes.",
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
			const res = await bridgeCall(endpointMap[params.action], params as unknown as Record<string, unknown>, signal, 60_000);
			const formatted = formatJsonResult(res);
			return {
				content: [{ type: "text", text: formatted.text }],
				details: res,
			};
		},
	});

	pi.registerTool({
		name: "video_compose",
		label: "Video Compose",
		description: "Hardware video editing via Android Media3 Transformer: trim/concat clips, still-to-video, overlays, audio mix, and GLSL GPU filters.",
		promptSnippet: "Compose, filter, and hardware-encode MP4 videos with Media3 Transformer",
		promptGuidelines: [
			"Use video_compose for hardware video editing and GLSL video filters instead of CPU ffmpeg when available.",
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
			return {
				content: [{ type: "text", text: formatJsonResult(payload).text }],
				details: payload,
			};
		},
	});

	pi.registerTool({
		name: "web_render",
		label: "WebView Render",
		description: "Android headless WebView engine: browse/extract http(s) URLs with JS & app-scoped CookieManager, or render HTML/SVG/Canvas/WebGL to PNG/MP4 (supports window.__renderAt(timeMs)).",
		promptSnippet: "Headless Android WebView for JS page extraction, screenshots, cookies, and HTML-to-MP4 rendering",
		promptGuidelines: [
			"Use web_render(url, mode=\"extract\") for JS-rendered web pages and web_render(html/htmlPath, mode=\"video\") for frame-accurate HTML animations.",
		],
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
			return {
				content: [{ type: "text", text: formatJsonResult(payload).text }],
				details: payload,
			};
		},
	});

	pi.registerTool({
		name: "shader_render",
		label: "AGSL Shader Render",
		description: "Android 13+ GPU shader renderer using AGSL RuntimeShader + HardwareRenderer/MediaCodec. Auto-binds uResolution, uTime, and optional uInput/uInputSize.",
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
			return {
				content: [{ type: "text", text: formatJsonResult(payload).text }],
				details: payload,
			};
		},
	});

	// Hot-sync active tools and structured prompt section before every agent turn.
	// When all capability groups are off, active tools are removed and the section is deleted (0 tokens).
	pi.on("before_agent_start", async (event) => {
		const live = await usableCapabilitySet();
		const usable = live ?? new Set<string>();
		const hasAny = syncActiveTools(pi, usable);
		const sections = (event as { systemPromptOptions?: { sections?: Record<string, string> } })
			.systemPromptOptions?.sections;
		if (!hasAny || live === null) {
			if (sections && "android_media" in sections) {
				delete sections.android_media;
			}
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
