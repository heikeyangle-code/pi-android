/**
 * Built-in Pi 1.7.0 extension (`builtin:pi-android-bridge`).
 *
 * 6 focused native Android tools across 4 opt-in capability groups:
 *  - `media_library`    [direct]   MediaStore query, track/EXIF inspect, keyframe extract, import/save
 *  - `video_compose`    [direct]   Media3 Transformer 1.11.1 timeline (multi-track PiP, filters, audio fade, GLSL)
 *  - `android_shizuku`  [direct]   Full Android shell via official Shizuku UserService (ADB uid=2000 / root)
 *  - `web_browser`      [deferred] Persistent hardware WebView sessions (open, eval, extract, screenshot, network, cookies, close)
 *  - `web_render`       [deferred] Deterministic HTML/SVG/Canvas/WebGL or URL -> PNG/JPG/WebP/MP4 via WebView + MediaCodec
 *  - `shader_render`    [deferred] Android 13+ AGSL RuntimeShader + HardwareRenderer/MediaCodec (multi-input images/buffers)
 *
 * Deferred tools stay at 0 schema tokens until discovered via `tool_search`, and remain
 * hidden whenever `gpu_renderer` is disabled.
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
	description: "Native Android MediaStore, Media3 Transformer video editing, headless WebView browser, AGSL/WebView GPU rendering, and Shizuku shell.",
	instructions: [
		"Paths: workspace-relative paths, guest absolute paths (/root/...), or MediaStore content:// URIs all work (leading @ is stripped).",
		"video_compose: clips[], videoTracks[] (PiP x/y/scale/alpha), audioTracks[] (gain/fadeInMs/fadeOutMs), overlays[], built-in blur/brightness/rgb, glsl ({fragment, uniforms}), output ({path, width, height, layout, frameRate, bitrate, videoMime, audioMime, hdrMode, transmuxVideo, transmuxAudio, saveToGallery, album}). Crop uses Media3 NDC [left, right, bottom, top] in -1..1.",
		"web_browser: persistent WebView sessions with VirtualDisplay GPU (WebGL), darkMode, fullPage screenshot, network log, and CookieManager.",
		"web_render: frame-accurate video via window.__renderAt(timeMs) stepped into MediaCodec; supports url/html/htmlPath, headers, cookies, userAgent, bitrateMode.",
		"shader_render: Android 13+ AGSL RuntimeShader; auto-binds uResolution, uTime, uInput/uInputSize, named inputImages/inputBuffers, tileMode, int/float/color uniforms.",
		"android_shizuku: full Android shell via Shizuku UserService (ADB uid=2000 or root uid=0).",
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
	format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const)),
	quality: Type.Optional(Type.Number({ description: "1..100 for jpg/webp" })),
	uri: Type.Optional(Type.String()),
	destPath: Type.Optional(Type.String()),
	path: Type.Optional(Type.String()),
	displayName: Type.Optional(Type.String()),
});

const GlslSpec = Type.Object({
	fragment: Type.String({ description: "GLSL ES 1.00 or 3.00 es fragment shader (uTexSampler, uTime, uResolution, vTexSamplingCoord)" }),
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
	crop: Type.Optional(Type.Array(Type.Number(), { description: "NDC [left, right, bottom, top] in -1..1" })),
	contrast: Type.Optional(Type.Number()),
	brightness: Type.Optional(Type.Number({ description: "-1..1" })),
	blur: Type.Optional(Type.Number({ description: "GaussianBlur sigma > 0" })),
	rgb: Type.Optional(Type.Object({ r: Type.Optional(Type.Number()), g: Type.Optional(Type.Number()), b: Type.Optional(Type.Number()) })),
	hue: Type.Optional(Type.Number()),
	saturation: Type.Optional(Type.Number()),
	lightness: Type.Optional(Type.Number()),
	grayscale: Type.Optional(Type.Boolean()),
	invert: Type.Optional(Type.Boolean()),
	gain: Type.Optional(Type.Number()),
	fadeInMs: Type.Optional(Type.Number()),
	fadeOutMs: Type.Optional(Type.Number()),
	glsl: Type.Optional(GlslSpec),
});

// Lean secondary track schema (avoids duplicating full ClipSpec in JSON Schema).
const VideoTrackSpec = Type.Object({
	source: Type.Optional(Type.String()),
	clips: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "optional clip objects (same shape as clips[])" })),
	startMs: Type.Optional(Type.Number()),
	endMs: Type.Optional(Type.Number()),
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
	fadeOutMs: Type.Optional(Type.Number()),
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
			hdrMode: Type.Optional(StringEnum(["keep", "tone_map_sdr", "tone_map_mediacodec"] as const)),
			transmuxVideo: Type.Optional(Type.Boolean()),
			transmuxAudio: Type.Optional(Type.Boolean()),
			saveToGallery: Type.Optional(Type.Boolean()),
			album: Type.Optional(Type.String()),
		}),
	),
});

const ShizukuParams = Type.Object({
	command: Type.String({ description: "Shell command to run as ADB (uid=2000) or root via Shizuku UserService" }),
	cwd: Type.Optional(Type.String({ description: "Optional working directory" })),
	timeoutMs: Type.Optional(Type.Number({ description: "Timeout in ms (default 30000; >30000 runs async with progress)" })),
	maxOutputBytes: Type.Optional(Type.Number({ description: "Max stdout/stderr bytes per stream (default 262144)" })),
	async: Type.Optional(Type.Boolean({ description: "Force background job polling for long commands" })),
});

const CookieEntrySpec = Type.Object({ url: Type.String(), cookie: Type.String() });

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
	darkMode: Type.Optional(Type.Boolean({ description: "enable WebSettingsCompat algorithmic darkening" })),
	fullPage: Type.Optional(Type.Boolean({ description: "screenshot: capture stitched full-page scroll (up to 4096px tall)" })),
	headers: Type.Optional(Type.Record(Type.String(), Type.String())),
	userAgent: Type.Optional(Type.String()),
	includeHtml: Type.Optional(Type.Boolean()),
	maxLinks: Type.Optional(Type.Number()),
	filter: Type.Optional(Type.String({ description: "network: URL substring filter" })),
	clear: Type.Optional(Type.Boolean({ description: "network/cookies: clear after/before" })),
	limit: Type.Optional(Type.Number()),
	set: Type.Optional(Type.Array(CookieEntrySpec)),
	cookies: Type.Optional(
		Type.Object({
			set: Type.Optional(Type.Array(CookieEntrySpec)),
			clear: Type.Optional(Type.Boolean()),
		}),
	),
	format: Type.Optional(StringEnum(["png", "jpg", "webp"] as const)),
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
	includeHtml: Type.Optional(Type.Boolean()),
	userAgent: Type.Optional(Type.String()),
	headers: Type.Optional(Type.Record(Type.String(), Type.String())),
	cookies: Type.Optional(
		Type.Object({
			set: Type.Optional(Type.Array(CookieEntrySpec)),
			clear: Type.Optional(Type.Boolean()),
			get: Type.Optional(Type.String()),
		}),
	),
	hardware: Type.Optional(Type.Boolean({ description: "default true (VirtualDisplay GPU / WebGL)" })),
	codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
	bitrate: Type.Optional(Type.Number()),
	bitrateMode: Type.Optional(StringEnum(["vbr", "cbr", "cq"] as const)),
	iFrameIntervalSec: Type.Optional(Type.Number()),
	format: Type.Optional(StringEnum(["mp4", "png", "jpg", "webp"] as const)),
	quality: Type.Optional(Type.Number({ description: "1..100 for jpg/webp" })),
	outputPath: Type.Optional(Type.String()),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

const ShaderRenderParams = Type.Object({
	agsl: Type.String({ description: "AGSL source (Android 13+); auto-binds uResolution, uTime, uInput, inputImages, inputBuffers" }),
	mode: Type.Optional(StringEnum(["image", "video"] as const)),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	fps: Type.Optional(Type.Number()),
	durationMs: Type.Optional(Type.Number()),
	timeSec: Type.Optional(Type.Number()),
	codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
	bitrate: Type.Optional(Type.Number()),
	bitrateMode: Type.Optional(StringEnum(["vbr", "cbr", "cq"] as const)),
	iFrameIntervalSec: Type.Optional(Type.Number()),
	format: Type.Optional(StringEnum(["png", "jpg", "webp", "mp4"] as const)),
	quality: Type.Optional(Type.Number({ description: "1..100 for jpg/webp" })),
	tileMode: Type.Optional(StringEnum(["clamp", "repeat", "mirror"] as const)),
	inputImage: Type.Optional(Type.String()),
	inputImages: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "named shader image inputs {uniformName: path}" })),
	inputBuffers: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "named raw/unpremultiplied shader buffers via setInputBuffer" })),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "float, float[], int, or #RRGGBB/#AARRGGBB color uniforms" })),
	outputPath: Type.Optional(Type.String()),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

// ------------------------------------------------------------ Tool Helpers ----

function formatJsonResult(data: unknown): { text: string; truncated: boolean } {
	const raw = JSON.stringify(data);
	const t = truncateHead(raw, { maxLines: DEFAULT_MAX_LINES, maxBytes: DEFAULT_MAX_BYTES });
	if (!t.truncated) return { text: t.content, truncated: false };
	const notice = `\n[output truncated: showing ${t.outputBytes} of ${t.totalBytes} bytes (${t.outputLines}/${t.totalLines} lines). Narrow your query/limit or inspect saved file directly.]`;
	return { text: `${t.content}${notice}`, truncated: true };
}

type CapabilityId = "media_library" | "video_engine" | "gpu_renderer" | "shizuku_shell";

interface ManagedTool {
	name: string;
	capability: CapabilityId;
	exposure: "direct" | "deferred";
}

const DIRECT_TOOLS: ManagedTool[] = [
	{ name: "media_library", capability: "media_library", exposure: "direct" },
	{ name: "video_compose", capability: "video_engine", exposure: "direct" },
	{ name: "android_shizuku", capability: "shizuku_shell", exposure: "direct" },
];

const DEFERRED_TOOLS: ManagedTool[] = [
	{ name: "web_browser", capability: "gpu_renderer", exposure: "deferred" },
	{ name: "web_render", capability: "gpu_renderer", exposure: "deferred" },
	{ name: "shader_render", capability: "gpu_renderer", exposure: "deferred" },
];

const DIRECT_NAMES = new Set(DIRECT_TOOLS.map((t) => t.name));
const DEFERRED_NAMES = new Set(DEFERRED_TOOLS.map((t) => t.name));

function buildGuidance(usable: Set<string>): string {
	const lines: string[] = [];
	if (usable.has("media_library")) {
		lines.push("- `media_library`: MediaStore list/inspect (with MediaExtractor tracks & EXIF)/frames/import/save.");
	}
	if (usable.has("video_engine")) {
		lines.push("- `video_compose`: Media3 Transformer hardware video editing, PiP videoTracks, blur/brightness/rgb/GLSL filters, audio mix & fade-in/out.");
	}
	if (usable.has("gpu_renderer")) {
		lines.push("- Deferred `android_media` tools (discover via `tool_search`): `web_browser` (persistent hardware WebView, darkMode, fullPage screenshot, network/cookies), `web_render` (HTML/WebGL -> MP4/PNG/WebP), `shader_render` (Android 13+ AGSL GPU shaders).");
	}
	if (usable.has("shizuku_shell")) {
		lines.push("- `android_shizuku`: run full Android shell commands via Shizuku UserService (ADB uid=2000 or root).");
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
		description: "Android MediaStore: list media, inspect metadata (tracks & EXIF), extract keyframes (timestamps or intervalMs), import to workspace, or save to Gallery.",
		promptSnippet: "Query Android MediaStore, inspect tracks/EXIF, extract video keyframes, or save media to Gallery",
		promptGuidelines: [
			"Use media_library(action=\"frames\") to inspect video footage before editing, then call read on the returned image paths to view frames.",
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
		description: "Android Media3 Transformer hardware editor: clips, multi-track PiP videoTracks, audioTracks (fadeInMs/fadeOutMs), timed overlays, blur/brightness/rgb/GLSL filters, and MP4 export.",
		promptSnippet: "Compose, filter, and hardware-encode MP4 videos with Media3 Transformer",
		promptGuidelines: [
			"Use video_compose for hardware video editing and GLSL/Media3 filters instead of CPU ffmpeg.",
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
		name: "android_shizuku",
		label: "Shizuku Shell",
		description: "Execute Android system shell commands via official Shizuku UserService (ADB uid=2000 or root uid=0; auto-compatible with Sui).",
		promptSnippet: "Run Android system shell commands via Shizuku UserService (ADB uid=2000 / root)",
		promptGuidelines: [
			"Use android_shizuku for Android OS commands requiring ADB/root privileges (pm, am, dumpsys, settings, input, screencap, logcat, etc.); avoid interactive TTY prompts.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("shizuku_shell"),
		annotations: { readOnlyHint: false, destructiveHint: true, openWorldHint: true },
		parameters: ShizukuParams,
		async execute(_toolCallId, params: Static<typeof ShizukuParams>, signal, onUpdate) {
			const reqTimeout = Math.max(35_000, Math.min((params.timeoutMs ?? 30_000) + 10_000, 120_000));
			const res = await bridgeCall<Record<string, unknown>>(
				"/app/shizuku/exec",
				params as unknown as Record<string, unknown>,
				signal,
				params.async || (params.timeoutMs ?? 30_000) > 30_000 ? 30_000 : reqTimeout,
			);
			if (typeof res.jobId === "string" && typeof res.status === "string") {
				const done = await waitForJob(res.jobId, {
					signal,
					maxWaitMs: Math.max(60_000, (params.timeoutMs ?? 300_000) + 30_000),
					onProgress: (st) => {
						onUpdate?.({
							content: [{ type: "text", text: `Shizuku (${st.stage}): ${st.progress}%` }],
							details: st as unknown as Record<string, unknown>,
						});
					},
				});
				const payload = done.output ?? (done as unknown as Record<string, unknown>);
				return { content: [{ type: "text", text: formatJsonResult(payload).text }], details: payload };
			}
			return { content: [{ type: "text", text: formatJsonResult(res).text }], details: res };
		},
	});

	const registerDeferredTools = (exposure: "deferred" | "hidden") => {
		pi.registerTool({
			name: "web_browser",
			label: "Headless WebView Browser",
			description: "Persistent hardware-accelerated Android WebView browser: open, eval JS, extract DOM/text/links, screenshot (viewport/fullPage), inspect network requests, manage CookieManager, close.",
			promptSnippet: "Control persistent headless Android WebView sessions with JS, network capture, and CookieManager",
			promptGuidelines: [
				"Use web_browser(action=\"open\") then eval/extract/network/screenshot, call read on saved screenshots to view them, and call web_browser(action=\"close\") when done.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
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
			description: "Deterministic offscreen WebView + MediaCodec renderer for HTML/SVG/Canvas/WebGL or URL to MP4/PNG/JPG/WebP (stepped via window.__renderAt(timeMs)).",
			promptSnippet: "Render HTML/SVG/Canvas/WebGL scenes to frame-accurate MP4 or image via WebView + MediaCodec",
			promptGuidelines: [
				"For animated MP4 output, define window.__renderAt(timeMs) in your HTML so each frame is stepped deterministically; call read on output image paths to inspect renders.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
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
			description: "Android 13+ AGSL RuntimeShader GPU renderer to PNG/JPG/WebP/MP4; supports uResolution, uTime, uInput, named inputImages/inputBuffers, tileMode, and float/int/color uniforms.",
			promptSnippet: "Render GPU images or videos from AGSL RuntimeShader code (Android 13+)",
			promptGuidelines: [
				"Write standard AGSL with half4 main(float2 fragCoord); uResolution and uTime are auto-bound, and inputImages/inputBuffers bind uniform shader + <name>Size.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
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
	};

	let deferredVisible = initial.has("gpu_renderer");
	registerDeferredTools(deferredVisible ? "deferred" : "hidden");

	const syncActiveTools = (usable: Set<string>): boolean => {
		const gpuUsable = usable.has("gpu_renderer");
		if (gpuUsable !== deferredVisible) {
			deferredVisible = gpuUsable;
			registerDeferredTools(gpuUsable ? "deferred" : "hidden");
		}

		const desiredDirect = new Set<string>();
		for (const tool of DIRECT_TOOLS) {
			if (usable.has(tool.capability)) desiredDirect.add(tool.name);
		}

		try {
			const current = pi.getActiveTools();
			const allRegistered = new Set(pi.getAllTools().map((t) => t.name));
			const next: string[] = [];
			const seen = new Set<string>();

			for (const name of current) {
				if (DIRECT_NAMES.has(name)) continue;
				// Preserve already-discovered deferred tools while gpu_renderer is usable;
				// only withdraw them when gpu_renderer is disabled.
				if (DEFERRED_NAMES.has(name) && !gpuUsable) continue;
				if (!seen.has(name)) {
					next.push(name);
					seen.add(name);
				}
			}

			for (const name of desiredDirect) {
				if (!seen.has(name)) {
					next.push(name);
					seen.add(name);
				}
			}

			// Ensure `tool_search` is active when deferred GPU tools are usable so the model can discover them.
			if (gpuUsable && allRegistered.has("tool_search") && !seen.has("tool_search")) {
				next.push("tool_search");
				seen.add("tool_search");
			}

			const unchanged = next.length === current.length && next.every((n, i) => current[i] === n);
			if (!unchanged) {
				pi.setActiveTools(next);
			}
		} catch {
			// Host without dynamic setActiveTools: defaultActive already applied.
		}
		return usable.size > 0;
	};

	pi.on("before_agent_start", async (event) => {
		const live = await usableCapabilitySet();
		const usable = live ?? new Set<string>();
		const hasAny = syncActiveTools(usable);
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
