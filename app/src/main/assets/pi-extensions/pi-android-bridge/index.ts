/**
 * Built-in Pi 1.7.0 extension (`builtin:pi-android-bridge`).
 *
 * 6 focused native Android tools across 4 opt-in capability groups:
 *  - `media_library`    [direct]   MediaStore list (sortable)/albums, parallel batch inspect + `.pi-doc.json` asset caching, EXIF/XMP UTF-8 edit/strip, multi-source per-timestamp frames (with failOnMissing), timeline `strip` (uniform/beatAligned/luma), contact_sheet/scene_cuts, summary-default BS.1770-5 analyze_audio, import, sync/async gallery save
 *  - `video_compose`    [direct]   Media3 Transformer 1.11.1 studio timeline: project files & `.pi-doc.json` + RFC 7396/6902 patch + `@file.json` refs, dryRun/validate + enriched timeline readback, `atMs` & `attachToClip`, instant `snapshot` + post-render `sampleFrames`/`verifyFrames`, `quality` ladder (`draft` 540p) + `targetSizeMb`, `prepareAssets` normalization cache, `beatSync` beat/bar/onset snapping, 22 dual-lane transitions (`fade_color`, `durationFromMotion`), per-clip `fit`/`ramp`/`fade`/`shaderPreset`, pixel `anchor`+`insetPx`+`safeArea`+multi-span `runs[]`+vertical CJK+API 33+ ICU line-breaking, 2-pass LUFS + `ambienceDuck` + companion `exportAudio` + honest codec/LUFS readback
 *  - `android_shizuku`  [direct]   Full Android shell via official Shizuku UserService (streaming pipes, stdin/env, process-group cleanup, packages/prop queries)
 *  - `web_browser`      [deferred] Persistent hardware WebView sessions (1 CSS px = 1 px viewport, open, eval/Promise, click, type, scroll, extract, screenshot, pdf, network/blockMedia, ProfileStore isolation, cookies, close)
 *  - `web_render`       [deferred] Deterministic HTML/SVG/Canvas/WebGL, offline cinema `template`s (`title`/`chapter`/`lower_third`/`quote`/`credit`), or URL -> MP4 (with optional audio & `sampleFrames`), PNG/JPG/WebP (`dpr=1.0` or `"device"`, `items[]`/`batch[]` & `frames[]`), DOM extract, or vector PDF
 *  - `shader_render`    [deferred] Built-in cinema `preset`s (`grain`/`light_leak`/`vignette`/`bokeh`/`film_halation`/`bloom`/`chromatic_aberration`/`duotone`), `inputVideo` zero-copy Media3 GL pass (API 28+) or AGSL video pass (API 33+) with Skia `blendMode`+`opacity`, `previewTimesMs` batch preview, multi-pass RenderEffect, GPU Canvas text `overlays[]`, and EGL MediaCodec
 *
 * Follows official Pi 1.7.0 Extension API:
 *  - `prepareArguments` parameter normalization & `@file.json` bridging
 *  - `outputSchema` + `structuredContent` for Pi `codemode`
 *  - 0 `anyOf` JSON Schema nodes across all 6 tools
 *  - `inlineImage` returning official Pi `ImageContent` blocks (with explicit skip diagnostics)
 *  - Lightweight `renderCall` / `renderResult` (zero heavy imports -> 0ms cold start impact)
 *  - `/android-bridge` slash command + `ctx.ui.setStatus` live progress
 */
import {
	DEFAULT_MAX_BYTES,
	DEFAULT_MAX_LINES,
	type ExtensionAPI,
	truncateHead,
} from "@earendil-works/pi-coding-agent";

// Zero-dependency JSON Schema 7 builder (TypeBox-compatible output without bundling ~200 KB of typebox into host.bundle.mjs).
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
import {
	bridgeCall,
	bridgeHealth,
	computeRenderMaxWaitMs,
	type InlineImageContent,
	type JobStatus,
	loadInitialUsableCapabilities,
	loadInlineImageWithReason,
	waitForJob,
} from "./client.ts";

const MEDIA_NAMESPACE = {
	name: "android_media",
	aliases: ["media", "android"],
	description: "On-device Android gallery, video editing, GPU rendering, headless browser, and Shizuku tools.",
	instructions: [
		"Paths: workspace-relative (resolved against current cwd), ~/..., absolute guest/phone (/sdcard/..., /system/fonts/...) paths, and MediaStore content:// URIs all work (leading @ stripped).",
		"Cross-tool `.pi-doc.json` manifest: pass project='film.pi-doc.json' to media_library(inspect/analyze_audio) and video_compose to share asset metadata, beats/onsets, composition patches, and renderHistory.",
		"Call tool_search first before invoking deferred tools directly: web_browser, web_render, shader_render.",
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
		stripPath: Type.Optional(Type.String()),
		warnings: Type.Optional(Type.Array(Type.String())),
	},
	{ additionalProperties: true },
);

const VideoComposeOutputSchema = Type.Object(
	{
		path: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		targetFps: Type.Optional(Type.Number()),
		quality: Type.Optional(Type.String()),
		draftScaledFrom: Type.Optional(Type.String()),
		timeline: Type.Optional(Type.Any()),
		sampleFrames: Type.Optional(Type.Array(Type.Any())),
		verifyFrames: Type.Optional(Type.Any()),
		warnings: Type.Optional(Type.Array(Type.String())),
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

const WebOutputSchema = Type.Object(
	{
		sessionId: Type.Optional(Type.String()),
		url: Type.Optional(Type.String()),
		title: Type.Optional(Type.String()),
		path: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		items: Type.Optional(Type.Array(Type.Any())),
		frames: Type.Optional(Type.Array(Type.Any())),
		warnings: Type.Optional(Type.Array(Type.String())),
	},
	{ additionalProperties: true },
);

const MediaLibraryParams = Type.Object(
	{
		action: StringEnum([
			"list",
			"albums",
			"inspect",
			"exif",
			"frames",
			"strip",
			"analyze_audio",
			"contact_sheet",
			"scene_cuts",
			"scan",
			"import",
			"save",
		] as const),
		source: Type.Optional(Type.String({ description: "path or content:// URI" })),
		sources: Type.Optional(Type.Array(Type.String(), { description: "batch inspect/frames/contact_sheet" })),
		items: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "frames: [{source,timestampsMs?,exact?,maxWidth?}]" })),
		project: Type.Optional(Type.String({ description: ".pi-doc.json cache path" })),
		type: Type.Optional(StringEnum(["all", "video", "image", "audio"] as const)),
		query: Type.Optional(Type.String()),
		album: Type.Optional(Type.String()),
		limit: Type.Optional(Type.Number()),
		offset: Type.Optional(Type.Number()),
		sortBy: Type.Optional(StringEnum(["dateModified", "dateAdded", "dateTaken", "name", "size", "duration"] as const)),
		sortOrder: Type.Optional(StringEnum(["desc", "asc"] as const)),
		stripAll: Type.Optional(Type.Boolean({ description: "exif: strip GPS/device/XMP" })),
		tags: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "exif map (UTF-8 via XMP)" })),
		outputPath: Type.Optional(Type.String()),
		outputDir: Type.Optional(Type.String()),
		destPath: Type.Optional(Type.String()),
		displayName: Type.Optional(Type.String()),
		timestampsMs: Type.Optional(Type.Array(Type.Number())),
		strictTimestamps: Type.Optional(Type.Boolean()),
		failOnMissing: Type.Optional(Type.Boolean()),
		intervalMs: Type.Optional(Type.Number()),
		thumbnail: Type.Optional(Type.Boolean()),
		exact: Type.Optional(Type.Boolean()),
		async: Type.Optional(Type.Boolean()),
		maxWidth: Type.Optional(Type.Number()),
		format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const)),
		quality: Type.Optional(Type.Number({ description: "1..100" })),
		inlineImage: Type.Optional(Type.Boolean()),
		buckets: Type.Optional(Type.Number({ description: "strip: 2..48 (def 12)" })),
		beatAligned: Type.Optional(Type.Boolean()),
		measureLuma: Type.Optional(Type.Boolean()),
		columns: Type.Optional(Type.Number()),
		rows: Type.Optional(Type.Number()),
		tileWidth: Type.Optional(Type.Number()),
		showTimestamps: Type.Optional(Type.Boolean()),
		framesPerSource: Type.Optional(Type.Number()),
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		computeBeats: Type.Optional(Type.Boolean()),
		summary: Type.Optional(Type.Boolean({ description: "analyze_audio: compact (def true)" })),
		maxBeats: Type.Optional(Type.Number()),
		maxOnsets: Type.Optional(Type.Number()),
		speechDetectionMode: Type.Optional(StringEnum(["auto", "energy"] as const)),
		threshold: Type.Optional(Type.Number({ description: "scene_cuts 0.1..0.9 (def 0.36)" })),
		sampleIntervalMs: Type.Optional(Type.Number()),
		maxSamples: Type.Optional(Type.Number()),
		minShotDurationMs: Type.Optional(Type.Number()),
		contactSheet: Type.Optional(Type.Boolean()),
		compact: Type.Optional(Type.Boolean({ description: "inspect(sources): compact probe rows" })),
		timeline: Type.Optional(Type.Boolean({ description: "analyze_audio: 100ms LUFS/peak/clip/DC curve+anomalies" })),
		stepMs: Type.Optional(Type.Any({ description: "scan: ms or 'everyFrame' (def 33)" })),
		region: Type.Optional(Type.Any({ description: "scan: 'full' or {x,y,w,h} normalized" })),
		detectors: Type.Optional(Type.Array(StringEnum(["black", "freeze", "scene"] as const))),
		zThreshold: Type.Optional(Type.Number({ description: "scan: anomaly z-score (def 3.5)" })),
	},
	{ additionalProperties: true },
);

const AudioChannelsMode = StringEnum(["mono", "stereo", "swap", "left_only", "right_only"] as const);
const FadeCurveMode = StringEnum(["linear", "equal_power"] as const);
const SoundscapePreset = StringEnum([
	"podcast_voice",
	"cinema_voice",
	"broadcast_master",
	"phone",
	"walkie_talkie",
	"radio",
	"muffled_wall",
	"underwater",
] as const);

const KeyframesArray = Type.Array(Type.Record(Type.String(), Type.Any()), {
	description: "[{timeMs,x?,y?,scale?,alpha?,rotation?,easing?}]",
});
const GainKeyframesArray = Type.Array(Type.Record(Type.String(), Type.Any()), {
	description: "[{timeMs,gain}]",
});
const BlurBgSpec = Type.Any({ description: "bool or {sigma=18,dim=0.86}" });
const GlslCompactSpec = Type.Object({
	fragment: Type.String({ description: "GLSL ES 1.00 / 300 es" }),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any())),
	startMs: Type.Optional(Type.Number()),
	endMs: Type.Optional(Type.Number()),
});

const ClipSpec = Type.Object(
	{
		source: Type.String(),
		isImage: Type.Optional(Type.Boolean()),
		freezeAtMs: Type.Optional(Type.Number({ description: "freeze frame at ms" })),
		startMs: Type.Optional(Type.Number({ description: "source trim in ms" })),
		endMs: Type.Optional(Type.Number({ description: "source trim out ms" })),
		durationMs: Type.Optional(Type.Number()),
		atMs: Type.Optional(Type.Number({ description: "absolute timeline start ms" })),
		frameRate: Type.Optional(Type.Number()),
		gapMs: Type.Optional(Type.Number()),
		fit: Type.Optional(Type.Any({ description: "'fill'|'blur_pad'|'letterbox'|'fit_width' or {mode,focus?:[x,y]}" })),
		transition: Type.Optional(Type.Any({ description: "crossfade|fade_black|fade_white|fade_color|wipe_*|push_*|slide_*|iris_*|zoom_*|blur_dissolve|glsl or {type,durationMs=500,easing?,feather?,fadeColor?}" })),
		transitionOut: Type.Optional(Type.Any()),
		fade: Type.Optional(Type.Any({ description: "{in?,out?,color?,curve?}" })),
		ramp: Type.Optional(Type.Any({ description: "{brightness?,contrast?,saturation?,exposure?,alpha?,blur?}" })),
		shaderPreset: Type.Optional(Type.Any({ description: "preset name or {preset,blendMode?,opacity?,params?}" })),
		speed: Type.Optional(Type.Number()),
		speedSegments: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()))),
		maintainPitch: Type.Optional(Type.Boolean()),
		removeAudio: Type.Optional(Type.Boolean()),
		removeVideo: Type.Optional(Type.Boolean()),
		rotation: Type.Optional(Type.Number({ description: "deg" })),
		scale: Type.Optional(Type.Number({ description: "0.05..4 (def 1)" })),
		alpha: Type.Optional(Type.Number({ description: "0..1" })),
		crop: Type.Optional(Type.Array(Type.Number(), { description: "[l,r,b,t] NDC -1..1" })),
		contrast: Type.Optional(Type.Number({ description: "-1..1 (def 0)" })),
		brightness: Type.Optional(Type.Number({ description: "-1..1 (def 0)" })),
		blur: Type.Optional(Type.Number({ description: "sigma 0..50" })),
		blurBackground: Type.Optional(BlurBgSpec),
		motion: Type.Optional(Type.Any({ description: "Ken Burns {fromScale,toScale,fromX,toX,...}" })),
		rgb: Type.Optional(Type.Record(Type.String(), Type.Number(), { description: "{r,g,b} 0..4" })),
		hue: Type.Optional(Type.Number({ description: "deg" })),
		saturation: Type.Optional(Type.Number({ description: "video -100..100 or -1..1" })),
		lightness: Type.Optional(Type.Number({ description: "video -100..100 or -1..1" })),
		grayscale: Type.Optional(Type.Boolean()),
		invert: Type.Optional(Type.Boolean()),
		lut: Type.Optional(Type.String({ description: ".cube or HaldCLUT PNG" })),
		colorGrade: Type.Optional(Type.Any()),
		chromaKey: Type.Optional(Type.Any()),
		lumaKey: Type.Optional(Type.Any()),
		mask: Type.Optional(Type.Any()),
		gain: Type.Optional(Type.Number({ description: "0..4 linear (def 1)" })),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		fadeCurve: Type.Optional(FadeCurveMode),
		gainKeyframes: Type.Optional(GainKeyframesArray),
		soundscape: Type.Optional(SoundscapePreset),
		audioSaturation: Type.Optional(Type.Any()),
		glsl: Type.Optional(Type.Any()),
	},
	{ additionalProperties: true },
);

const LayoutSpec = Type.Object(
	{
		x: Type.Optional(Type.Number({ description: "NDC -1..1" })),
		y: Type.Optional(Type.Number({ description: "NDC -1..1 (+y up)" })),
		overlayAnchorX: Type.Optional(Type.Number()),
		overlayAnchorY: Type.Optional(Type.Number()),
		scale: Type.Optional(Type.Number({ description: "0.05..4 (def 1)" })),
		alpha: Type.Optional(Type.Number({ description: "0..1" })),
		rotation: Type.Optional(Type.Number({ description: "deg" })),
		startMs: Type.Optional(Type.Number({ description: "timeline ms" })),
		endMs: Type.Optional(Type.Number({ description: "timeline ms" })),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		keyframes: Type.Optional(KeyframesArray),
	},
	{ additionalProperties: true },
);

const VideoTrackSpec = Type.Object(
	{
		source: Type.Optional(Type.String()),
		isImage: Type.Optional(Type.Boolean()),
		clips: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()))),
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		gapMs: Type.Optional(Type.Number()),
		loop: Type.Optional(Type.Boolean()),
		removeAudio: Type.Optional(Type.Boolean()),
		removeVideo: Type.Optional(Type.Boolean()),
		x: Type.Optional(Type.Number({ description: "NDC -1..1" })),
		y: Type.Optional(Type.Number({ description: "NDC -1..1 (+y up)" })),
		overlayAnchorX: Type.Optional(Type.Number()),
		overlayAnchorY: Type.Optional(Type.Number()),
		scale: Type.Optional(Type.Number({ description: "0.05..4 (def 0.5)" })),
		alpha: Type.Optional(Type.Number({ description: "0..1" })),
		rotation: Type.Optional(Type.Number({ description: "deg" })),
		keyframes: Type.Optional(KeyframesArray),
	},
	{ additionalProperties: true },
);

const AudioTrackSpec = Type.Object(
	{
		source: Type.String(),
		startMs: Type.Optional(Type.Number({ description: "source trim in ms" })),
		endMs: Type.Optional(Type.Number({ description: "source trim out ms" })),
		timelineStartMs: Type.Optional(Type.Number({ description: "timeline start ms (def 0)" })),
		timelineEndMs: Type.Optional(Type.Number({ description: "timeline stop ms" })),
		trimToVideo: Type.Optional(Type.Boolean({ description: "def true" })),
		loop: Type.Optional(Type.Boolean()),
		gain: Type.Optional(Type.Number({ description: "0..4 linear (def 1)" })),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		fadeCurve: Type.Optional(FadeCurveMode),
		gainKeyframes: Type.Optional(GainKeyframesArray),
		autoDuck: Type.Optional(Type.Any({ description: "bool or {mode,duckDb,attackMs,releaseMs}" })),
		soundscape: Type.Optional(SoundscapePreset),
	},
	{ additionalProperties: true },
);

const OverlaySpec = Type.Object(
	{
		type: StringEnum(["text", "styled_text", "image", "lottie", "progress_bar", "timecode", "subtitles"] as const),
		text: Type.Optional(Type.String()),
		runs: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "[{text,sizePx?,color?,background?,bold?,italic?,fontPath?}]" })),
		vertical: Type.Optional(Type.Boolean({ description: "vertical CJK" })),
		source: Type.Optional(Type.String({ description: "image / lottie / srt|vtt" })),
		fontPath: Type.Optional(Type.String()),
		fontTtcIndex: Type.Optional(Type.Number()),
		cues: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "[{startMs,endMs,text,words?:[{startMs,endMs,text}]}]" })),
		karaoke: Type.Optional(Type.Boolean()),
		highlightColor: Type.Optional(Type.String()),
		highlightBgColor: Type.Optional(Type.String()),
		animation: Type.Optional(StringEnum(["none", "pop", "slide_up", "fade", "karaoke_fill"] as const)),
		attachToClip: Type.Optional(Type.Number({ description: "clip index" })),
		offsetMs: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		anchorTo: Type.Optional(StringEnum(["start", "end"] as const)),
		anchor: Type.Optional(StringEnum(["top-left", "top-center", "top-right", "center-left", "center", "center-right", "bottom-left", "bottom-center", "bottom-right"] as const, { description: "overrides x/y" })),
		insetPx: Type.Optional(Type.Any({ description: "number or {x,y}" })),
		safeArea: Type.Optional(Type.Any()),
		x: Type.Optional(Type.Number({ description: "NDC -1..1" })),
		y: Type.Optional(Type.Number({ description: "NDC -1..1 (+y up; subtitles -0.78)" })),
		overlayAnchorX: Type.Optional(Type.Number()),
		overlayAnchorY: Type.Optional(Type.Number()),
		scale: Type.Optional(Type.Number({ description: "0.05..4 (def 1)" })),
		alpha: Type.Optional(Type.Number({ description: "0..1" })),
		rotation: Type.Optional(Type.Number({ description: "deg" })),
		color: Type.Optional(Type.String()),
		strokeColor: Type.Optional(Type.String()),
		strokeWidth: Type.Optional(Type.Number()),
		background: Type.Optional(Type.String()),
		backgroundAlpha: Type.Optional(Type.Number()),
		cornerRadius: Type.Optional(Type.Number()),
		paddingPx: Type.Optional(Type.Number()),
		maxWidthPx: Type.Optional(Type.Number()),
		letterSpacing: Type.Optional(Type.Number()),
		lineSpacingMult: Type.Optional(Type.Number()),
		autoShrink: Type.Optional(Type.Boolean()),
		maxLines: Type.Optional(Type.Number()),
		bold: Type.Optional(Type.Boolean()),
		italic: Type.Optional(Type.Boolean()),
		shadow: Type.Optional(Type.Boolean()),
		align: Type.Optional(StringEnum(["left", "center", "right"] as const)),
		sizePx: Type.Optional(Type.Number()),
		startMs: Type.Optional(Type.Number({ description: "timeline show ms" })),
		endMs: Type.Optional(Type.Number({ description: "timeline hide ms" })),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		keyframes: Type.Optional(KeyframesArray),
	},
	{ additionalProperties: true },
);

const VideoComposeParams = Type.Object(
	{
		clips: Type.Optional(Type.Array(ClipSpec, { description: "clip list (or '@clips.json')" })),
		project: Type.Optional(Type.String({ description: "project JSON / .pi-doc.json" })),
		patch: Type.Optional(Type.Any({ description: "RFC 7396 merge patch or RFC 6902 patch[]" })),
		saveProject: Type.Optional(Type.Any()),
		dumpProject: Type.Optional(Type.String()),
		dumpOnly: Type.Optional(Type.Boolean()),
		dryRun: Type.Optional(Type.Boolean({ description: "validate & return computed timeline" })),
		validate: Type.Optional(Type.Boolean({ description: "preflight all assets/fonts without throwing" })),
		snapshot: Type.Optional(Type.Any({ description: "instant PNG at ms or {timeMs,maxWidth?,outputPath?}" })),
		sampleFrames: Type.Optional(Type.Array(Type.Number(), { description: "post-render sample ms[]" })),
		verifyFrames: Type.Optional(Type.Any({ description: "true or {timestampsMs?,crop?,region?,compare?:'surround',nativeRes?,strip?,luma?}" })),
		inlineImage: Type.Optional(Type.Boolean()),
		prepareAssets: Type.Optional(Type.Any({ description: "bool or {targetFps?,maxLongSide?,forceSdr?}" })),
		beatSync: Type.Optional(Type.Any({ description: "bool or {source?,cutOn?,beatsPerBar?,mode?}" })),
		safeArea: Type.Optional(Type.Any({ description: "true|'title'|'action'|'reels'|'shorts'|{leftPx,...}" })),
		safeAreaGuide: Type.Optional(Type.Boolean()),
		ambienceDuck: Type.Optional(Type.Any({ description: "bool or {onTrack?,duckDb?,thresholdDb?}" })),
		primaryLayout: Type.Optional(LayoutSpec),
		videoTracks: Type.Optional(Type.Array(VideoTrackSpec)),
		audioTracks: Type.Optional(Type.Array(AudioTrackSpec)),
		audio: Type.Optional(
			Type.Object(
				{
					gain: Type.Optional(Type.Number({ description: "0..4 linear" })),
					fadeInMs: Type.Optional(Type.Number()),
					fadeOutMs: Type.Optional(Type.Number()),
					fadeCurve: Type.Optional(FadeCurveMode),
					gainKeyframes: Type.Optional(GainKeyframesArray),
					normalizeLufs: Type.Optional(Type.Number({ description: "2-pass LUFS (-14/-16/-23)" })),
					truePeakLimitDb: Type.Optional(Type.Number({ description: "dBTP (def -1.0)" })),
					soundscape: Type.Optional(SoundscapePreset),
					eq: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "[{type,freqHz,gainDb?,q?}]" })),
					compressor: Type.Optional(Type.Any({ description: "bool|{thresholdDb,ratio,attackMs,releaseMs}" })),
					limiter: Type.Optional(Type.Any({ description: "bool|{ceilingDb,lookaheadMs,releaseMs}" })),
					denoise: Type.Optional(Type.Any({ description: "bool|{strength}" })),
					reverb: Type.Optional(Type.Any({ description: "bool|{roomSize,damping,wet,dry}" })),
					channels: Type.Optional(AudioChannelsMode),
					channelBalance: Type.Optional(Type.Number({ description: "-1..1" })),
					pitch: Type.Optional(Type.Number({ description: "0.25..4" })),
					sampleRate: Type.Optional(Type.Number({ description: "Hz" })),
					skipSilence: Type.Optional(Type.Boolean()),
				},
				{ additionalProperties: true },
			),
		),
		overlays: Type.Optional(Type.Array(OverlaySpec)),
		blurBackground: Type.Optional(BlurBgSpec),
		lut: Type.Optional(Type.String()),
		shaderPreset: Type.Optional(Type.Any({ description: "grain|light_leak|vignette|bokeh|film_halation|bloom|chromatic_aberration|duotone" })),
		colorGrade: Type.Optional(Type.Any({ description: "{exposure,contrast,temperature,tint,highlights,shadows,vibrance,lift,gamma,gain,acesFilmic,vignette,sharpen,grain,halation}" })),
		chromaKey: Type.Optional(Type.Any({ description: "bool|{color='#00FF00',similarity=0.34,smoothness=0.12,spill=0.55}" })),
		lumaKey: Type.Optional(Type.Any({ description: "bool|{threshold=0.08,smoothness=0.16,invert=false}" })),
		mask: Type.Optional(Type.Any({ description: "{shape:'rounded_rect'|'circle'|'ellipse'|'linear_gradient'|'radial_gradient',cornerRadius?,feather?,invert?}" })),
		glsl: Type.Optional(GlslCompactSpec),
		output: Type.Optional(
			Type.Object(
				{
					path: Type.Optional(Type.String()),
					quality: Type.Optional(Type.Any({ description: "'draft'(540p/24fps)|'low'|'medium'|'high'|'master'|1..5" })),
					targetSizeMb: Type.Optional(Type.Number()),
					exportAudio: Type.Optional(Type.Any({ description: "bool, path, or {path?,container?}" })),
					container: Type.Optional(StringEnum(["mp4", "fmp4", "m4a", "aac", "ogg", "webm", "wav"] as const)),
					width: Type.Optional(Type.Number()),
					height: Type.Optional(Type.Number()),
					layout: Type.Optional(StringEnum(["scale_to_fit", "scale_to_fit_with_crop", "stretch"] as const)),
					resampling: Type.Optional(StringEnum(["default", "lanczos"] as const)),
					frameRate: Type.Optional(Type.Number()),
					cfr: Type.Optional(Type.Boolean({ description: "strict constant frame rate output" })),
					bitrate: Type.Optional(Type.Number({ description: "bps" })),
					bitrateMode: Type.Optional(StringEnum(["vbr", "cbr"] as const)),
					iFrameIntervalSec: Type.Optional(Type.Number()),
					maxBFrames: Type.Optional(Type.Number()),
					audioBitrate: Type.Optional(Type.Number({ description: "bps" })),
					codecDbLite: Type.Optional(Type.Boolean()),
					videoMime: Type.Optional(StringEnum(["auto", "h264", "h265", "hevc", "av1", "vp9", "vp8"] as const)),
					audioMime: Type.Optional(StringEnum(["aac", "opus", "vorbis"] as const)),
					hdrMode: Type.Optional(StringEnum(["keep", "tone_map_sdr", "tone_map_mediacodec", "force_sdr"] as const)),
					retainUltraHdr: Type.Optional(Type.Boolean()),
					transmuxVideo: Type.Optional(Type.Boolean({ description: "lossless copy (no fx/transitions)" })),
					transmuxAudio: Type.Optional(Type.Boolean({ description: "lossless copy (no fx/mix)" })),
					mp4EditListTrim: Type.Optional(Type.Boolean({ description: "single-clip pure trim" })),
					portraitEncoding: Type.Optional(Type.Boolean({ description: "auto-true when w<h" })),
					resumeFromPath: Type.Optional(Type.String({ description: "mp4 only, no speed" })),
					previewOnly: Type.Optional(Type.Boolean({ description: "instant .pi-comp.json draft" })),
					saveToGallery: Type.Optional(Type.Boolean()),
					album: Type.Optional(Type.String()),
				},
				{ additionalProperties: true },
			),
		),
	},
	{ additionalProperties: true },
);

const ShizukuParams = Type.Object({
	action: Type.Optional(StringEnum(["exec", "packages", "prop", "status"] as const)),
	command: Type.Optional(Type.String({ description: "exec: shell command (ADB/root)" })),
	cwd: Type.Optional(Type.String()),
	stdin: Type.Optional(Type.String()),
	env: Type.Optional(Type.Record(Type.String(), Type.String())),
	timeoutMs: Type.Optional(Type.Number({ description: "ms (def 30000)" })),
	maxOutputBytes: Type.Optional(Type.Number()),
	async: Type.Optional(Type.Boolean()),
	filter: Type.Optional(Type.String()),
	includeSystem: Type.Optional(Type.Boolean()),
	limit: Type.Optional(Type.Number()),
	key: Type.Optional(Type.String({ description: "prop key" })),
});

const CookieEntrySpec = Type.Object({ url: Type.String(), cookie: Type.String() });
const RenderAudioMuxSpec = Type.Any({ description: "audio path or {source,startMs?,endMs?,loop?,gain?,...}" });

const WebBrowserParams = Type.Object({
	action: StringEnum([
		"open",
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
		"sessions",
	] as const),
	sessionId: Type.Optional(Type.String()),
	url: Type.Optional(Type.String()),
	html: Type.Optional(Type.String()),
	htmlPath: Type.Optional(Type.String()),
	script: Type.Optional(Type.String({ description: "eval: JS (awaits Promises)" })),
	selector: Type.Optional(Type.String()),
	text: Type.Optional(Type.String()),
	submit: Type.Optional(Type.Boolean()),
	x: Type.Optional(Type.Number()),
	y: Type.Optional(Type.Number()),
	deltaX: Type.Optional(Type.Number()),
	deltaY: Type.Optional(Type.Number()),
	position: Type.Optional(StringEnum(["top", "bottom"] as const)),
	waitForSelector: Type.Optional(Type.String()),
	waitMs: Type.Optional(Type.Number()),
	timeoutMs: Type.Optional(Type.Number()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	hardware: Type.Optional(Type.Boolean()),
	isolatedProfile: Type.Optional(Type.Boolean()),
	blockMedia: Type.Optional(Type.Boolean()),
	blockUrls: Type.Optional(Type.Array(Type.String())),
	darkMode: Type.Optional(Type.Boolean()),
	initScript: Type.Optional(Type.String()),
	fullPage: Type.Optional(Type.Boolean()),
	maxHeight: Type.Optional(Type.Number()),
	headers: Type.Optional(Type.Record(Type.String(), Type.String())),
	userAgent: Type.Optional(Type.String({ description: "def desktop; 'mobile' for stock" })),
	includeHtml: Type.Optional(Type.Boolean()),
	maxLinks: Type.Optional(Type.Number()),
	filter: Type.Optional(Type.String()),
	clear: Type.Optional(Type.Boolean()),
	limit: Type.Optional(Type.Number()),
	set: Type.Optional(Type.Array(CookieEntrySpec)),
	cookies: Type.Optional(
		Type.Object({
			set: Type.Optional(Type.Array(CookieEntrySpec)),
			clear: Type.Optional(Type.Boolean()),
		}),
	),
	format: Type.Optional(StringEnum(["png", "jpg", "webp"] as const)),
	quality: Type.Optional(Type.Number()),
	pageSize: Type.Optional(StringEnum(["a4", "letter", "legal", "a3", "a5"] as const)),
	pageWidthPt: Type.Optional(Type.Number()),
	pageHeightPt: Type.Optional(Type.Number()),
	landscape: Type.Optional(Type.Boolean()),
	marginMm: Type.Optional(Type.Number()),
	maxPages: Type.Optional(Type.Number()),
	inlineImage: Type.Optional(Type.Boolean()),
	outputPath: Type.Optional(Type.String()),
});

const WebRenderParams = Type.Object(
	{
		url: Type.Optional(Type.String()),
		html: Type.Optional(Type.String()),
		htmlPath: Type.Optional(Type.String()),
		template: Type.Optional(StringEnum(["title", "chapter", "lower_third", "quote", "credit"] as const)),
		templateParams: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "{title,subtitle?,eyebrow?,theme?,...}" })),
		mode: Type.Optional(StringEnum(["video", "image", "extract", "pdf"] as const)),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		dpr: Type.Optional(Type.Any({ description: "0.5..4.0 or 'device' (def 1.0)" })),
		items: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "batch up to 64 cards [{html|template,outputPath,...}]" })),
		frames: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "multi-frame [{timeMs?,evalJs?,outputPath}]" })),
		sampleFrames: Type.Optional(Type.Array(Type.Number())),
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
				get: Type.Optional(Type.Any()),
			}),
		),
		hardware: Type.Optional(Type.Boolean()),
		requireHardware: Type.Optional(Type.Boolean({ description: "fail if backgrounded (WebGL)" })),
		initScript: Type.Optional(Type.String()),
		codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
		bitrate: Type.Optional(Type.Number({ description: "bps" })),
		bitrateMode: Type.Optional(StringEnum(["vbr", "cbr", "cq"] as const)),
		iFrameIntervalSec: Type.Optional(Type.Number()),
		audio: Type.Optional(RenderAudioMuxSpec),
		format: Type.Optional(StringEnum(["mp4", "png", "jpg", "webp", "pdf"] as const)),
		quality: Type.Optional(Type.Number()),
		pageSize: Type.Optional(StringEnum(["a4", "letter", "legal", "a3", "a5"] as const)),
		pageWidthPt: Type.Optional(Type.Number()),
		pageHeightPt: Type.Optional(Type.Number()),
		landscape: Type.Optional(Type.Boolean()),
		marginMm: Type.Optional(Type.Number()),
		maxPages: Type.Optional(Type.Number()),
		inlineImage: Type.Optional(Type.Boolean()),
		outputPath: Type.Optional(Type.String()),
		saveToGallery: Type.Optional(Type.Boolean()),
		album: Type.Optional(Type.String()),
	},
	{ additionalProperties: true },
);

const ShaderPassSpec = Type.Object({
	agsl: Type.Optional(Type.String()),
	inputShaderName: Type.Optional(Type.String()),
	blurRadius: Type.Optional(Type.Number()),
	inputImage: Type.Optional(Type.String()),
	inputImages: Type.Optional(Type.Record(Type.String(), Type.String())),
	inputBuffers: Type.Optional(Type.Record(Type.String(), Type.String())),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any())),
});

const ShaderRenderParams = Type.Object(
	{
		preset: Type.Optional(Type.Any({ description: "grain|light_leak|vignette|bokeh|film_halation|bloom|chromatic_aberration|duotone" })),
		presetParams: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "{intensity?,speed?,size?,threshold?,colorA?,colorB?}" })),
		blendMode: Type.Optional(StringEnum(["normal", "screen", "multiply", "overlay", "add", "soft_light", "lighten", "darken"] as const)),
		opacity: Type.Optional(Type.Number({ description: "0..1" })),
		inputVideo: Type.Optional(Type.String({ description: "video path (API 28+ Media3 GL or API 33+ AGSL)" })),
		glsl: Type.Optional(Type.String()),
		muteAudio: Type.Optional(Type.Boolean()),
		agsl: Type.Optional(Type.String({ description: "AGSL source (Android 13+)" })),
		passes: Type.Optional(Type.Array(ShaderPassSpec)),
		overlays: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "GPU text overlays [{text,x?,y?,sizePx?,color?,fontPath?,startMs?,endMs?}]" })),
		blurRadius: Type.Optional(Type.Number()),
		previewTimesMs: Type.Optional(Type.Array(Type.Number(), { description: "batch preview/sample timestamps ms" })),
		mode: Type.Optional(StringEnum(["image", "video"] as const)),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		fps: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		timeSec: Type.Optional(Type.Number({ description: "sec" })),
		codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
		bitrate: Type.Optional(Type.Number({ description: "bps" })),
		bitrateMode: Type.Optional(StringEnum(["vbr", "cbr", "cq"] as const)),
		iFrameIntervalSec: Type.Optional(Type.Number()),
		audio: Type.Optional(RenderAudioMuxSpec),
		format: Type.Optional(StringEnum(["png", "jpg", "webp", "mp4"] as const)),
		quality: Type.Optional(Type.Number()),
		opaque: Type.Optional(Type.Boolean({ description: "def false for png/webp" })),
		tileMode: Type.Optional(StringEnum(["clamp", "repeat", "mirror", "decal"] as const)),
		fitMode: Type.Optional(StringEnum(["raw", "stretch", "cover", "contain"] as const)),
		inputImage: Type.Optional(Type.String()),
		inputImages: Type.Optional(Type.Record(Type.String(), Type.String())),
		inputBuffers: Type.Optional(Type.Record(Type.String(), Type.String())),
		uniforms: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "float|float[]|int|bool|#RRGGBB" })),
		inlineImage: Type.Optional(Type.Boolean()),
		outputPath: Type.Optional(Type.String()),
		saveToGallery: Type.Optional(Type.Boolean()),
		album: Type.Optional(Type.String()),
	},
	{ additionalProperties: true },
);

// ------------------------------------------------------------ Tool Helpers ----

function formatJsonResult(data: unknown): { text: string; truncated: boolean } {
	const compact = JSON.stringify(data) ?? "null";
	if (Buffer.byteLength(compact, "utf8") <= DEFAULT_MAX_BYTES) {
		return { text: compact, truncated: false };
	}
	// Multi-line JSON prevents Pi SDK truncateHead from returning 0 bytes when single-line JSON > 50 KB.
	const pretty = JSON.stringify(data, null, 2) ?? compact;
	const t = truncateHead(pretty, { maxLines: DEFAULT_MAX_LINES, maxBytes: DEFAULT_MAX_BYTES });
	let content = t.content;
	if (!content && pretty.length > 0) {
		// Fallback when a single JSON string line itself exceeds DEFAULT_MAX_BYTES.
		const buf = Buffer.from(pretty, "utf8");
		content = buf.subarray(0, Math.min(buf.length, DEFAULT_MAX_BYTES)).toString("utf8");
	}
	if (!t.truncated) return { text: content, truncated: false };
	const notice = `\n[output truncated: showing ${t.outputBytes || Buffer.byteLength(content, "utf8")} of ${t.totalBytes} bytes (${t.outputLines}/${t.totalLines} lines). Use smaller limit/offset, summary=true (analyze_audio), or inspect the saved file directly.]`;
	return { text: `${content}${notice}`, truncated: true };
}

function withRequestCwd(body: Record<string, unknown>, ctx?: { cwd?: string }): Record<string, unknown> {
	if (typeof body.cwd === "string" && body.cwd.trim().length > 0) return body;
	const cwd = (typeof ctx?.cwd === "string" && ctx.cwd.trim().length > 0 ? ctx.cwd.trim() : "") || process.cwd();
	return cwd ? { ...body, cwd } : body;
}

async function collectInlineImages(
	paths: Array<string | undefined>,
	maxCount = 4,
): Promise<{ images: InlineImageContent[]; skipReasons: string[] }> {
	const images: InlineImageContent[] = [];
	const skipReasons: string[] = [];
	for (const p of paths.slice(0, maxCount)) {
		const res = await loadInlineImageWithReason(p);
		if (res.image) images.push(res.image);
		else if (res.skipReason) skipReasons.push(res.skipReason);
	}
	return { images, skipReasons };
}

function withInlineSkipWarnings(
	payload: Record<string, unknown>,
	skipReasons: string[],
): Record<string, unknown> {
	if (skipReasons.length === 0) return payload;
	const existing = Array.isArray(payload.warnings) ? (payload.warnings as unknown[]) : [];
	return {
		...payload,
		warnings: [...existing, ...skipReasons.map((r) => `inlineImage skipped: ${r}`)],
	};
}

function stripAtPrefix(value: unknown): unknown {
	if (typeof value === "string" && value.startsWith("@")) return value.slice(1).trim();
	return value;
}

function normalizePathFields(obj: Record<string, unknown>, keys: string[]): Record<string, unknown> {
	const next: Record<string, unknown> = { ...obj };
	for (const k of keys) {
		if (k in next) next[k] = stripAtPrefix(next[k]);
	}
	return next;
}

/** Zero-import lightweight Pi TUI component for crisp tool cards (preserves 0ms cold-start). */
function textComponent(lines: string[]) {
	return {
		render: (width: number) => {
			if (width <= 0) return lines;
			return lines.flatMap((l) => l.split("\n"));
		},
		invalidate: () => {},
	};
}

function renderResultWithExpand(
	summary: string,
	result: { content?: Array<{ type: string; text?: string }> },
	opts: { expanded?: boolean; isPartial?: boolean } | undefined,
	theme: { fg: (color: "muted" | "toolOutput", text: string) => string },
) {
	if (!opts?.expanded || opts?.isPartial) return textComponent([summary]);
	const firstText = result.content?.find((c) => c.type === "text" && typeof c.text === "string")?.text;
	if (!firstText) return textComponent([summary]);
	const rawLines = firstText.split("\n");
	const limit = 24;
	const shown = rawLines.slice(0, limit).map((l) => theme.fg("toolOutput", l));
	if (rawLines.length > limit) {
		shown.push(theme.fg("muted", `… (${rawLines.length - limit} more lines)`));
	}
	return textComponent([summary, ...shown]);
}

function formatBytesShort(bytes: unknown): string {
	const n = typeof bytes === "number" ? bytes : 0;
	if (n <= 0) return "";
	if (n < 1024) return `${n}B`;
	if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)}KB`;
	return `${(n / (1024 * 1024)).toFixed(1)}MB`;
}

function buildResultWithImages(
	payload: Record<string, unknown>,
	images: InlineImageContent[],
) {
	const content: Array<{ type: "text"; text: string } | InlineImageContent> = [
		{ type: "text", text: formatJsonResult(payload).text },
		...images,
	];
	return {
		content,
		details: payload,
		structuredContent: payload as never,
	};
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
		description: "Browse Android gallery/albums, inspect media/EXIF/XMP (single or parallel sources[]), edit/strip EXIF, extract frames/strips/contact sheets, detect scene cuts, analyze BS.1770-5 LUFS/BPM, import, or save.",
		promptSnippet: "Browse gallery, batch inspect media/EXIF, extract frames/strips/contact sheets, detect cuts, analyze LUFS/BPM, import or save",
		promptGuidelines: [
			"Use media_library(action=\"inspect\", sources=[...], project=\"film.pi-doc.json\") and media_library(action=\"analyze_audio\") before editing; pass inlineImage=true on frames/strip/contact_sheet/scene_cuts to view images directly.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("media_library"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaLibraryParams,
		outputSchema: MediaOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof MediaLibraryParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["source", "uri", "path", "destPath", "outputPath", "outputDir", "project"]);
			if (Array.isArray(obj.sources)) {
				obj.sources = obj.sources.map((s) => stripAtPrefix(s));
			}
			if (Array.isArray(obj.items)) {
				obj.items = obj.items.map((it) =>
					it && typeof it === "object" ? normalizePathFields(it as Record<string, unknown>, ["source", "uri", "path"]) : it,
				);
			}
			if (obj.action === "list_albums") obj.action = "albums";
			if (obj.action === "batch_inspect" || obj.action === "batchInspect") obj.action = "inspect";
			if (obj.action === "probeBatch" || obj.action === "probe_batch") {
				obj.action = "inspect";
				if (obj.compact === undefined) obj.compact = true;
			}
			if (obj.action === "audioScan" || obj.action === "audio_scan") {
				obj.action = "analyze_audio";
				obj.timeline = true;
			}
			if (obj.action === "timeline_strip" || obj.action === "timelineStrip") obj.action = "strip";
			if (obj.action === "strip_exif" || obj.action === "stripExif") {
				obj.action = "exif";
				obj.stripAll = true;
			}
			if (obj.action === "analyzeAudio" || obj.action === "audio_analyze") obj.action = "analyze_audio";
			if (obj.action === "contactSheet") obj.action = "contact_sheet";
			if (obj.action === "sceneCuts") obj.action = "scene_cuts";
			if (obj.action === "scene_cuts" && obj.inlineImage === true && obj.contactSheet === undefined) {
				obj.contactSheet = true;
			}
			if (typeof obj.format === "string" && obj.format.toLowerCase() === "jpeg") obj.format = "jpg";
			const unifiedSource =
				(typeof obj.source === "string" && obj.source.trim()) ||
				(typeof obj.path === "string" && obj.path.trim()) ||
				(typeof obj.uri === "string" && obj.uri.trim()) ||
				"";
			if (unifiedSource) {
				if (!obj.source) obj.source = unifiedSource;
				if (obj.action === "import" && !obj.uri) obj.uri = unifiedSource;
				if (obj.action === "save" && !obj.path) obj.path = unifiedSource;
			}
			return obj as Static<typeof MediaLibraryParams>;
		},
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "…";
			const batchTag = Array.isArray(args?.items) && args.items.length > 0
				? `${args.items.length} item(s)`
				: Array.isArray(args?.sources) && args.sources.length > 0
					? `${args.sources.length} source(s)`
					: null;
			const target = batchTag ?? args?.source ?? args?.path ?? args?.uri ?? args?.query ?? args?.album ?? args?.type ?? "";
			const line = `${theme.bold("media_library")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 60))}` : ""}`;
			return textComponent([line]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", "ok");
			if (typeof d.integratedLufs === "number") {
				const lufs = `${d.integratedLufs.toFixed(1)} LUFS`;
				const tp = typeof d.truePeakDbtp === "number" ? ` · ${d.truePeakDbtp.toFixed(1)} dBTP` : "";
				const bpm = typeof d.bpm === "number" && d.bpm > 0 ? ` · ${d.bpm} BPM` : "";
				const musicTag = d.isLikelyMusic ? " · music" : Array.isArray(d.speechRanges) ? ` · ${d.speechRanges.length} speech` : "";
				summary = theme.fg("success", `${lufs}${tp}${bpm}${musicTag}`);
			} else if (Array.isArray(d.shots)) {
				const cuts = typeof d.cutCount === "number" ? d.cutCount : Math.max(0, d.shots.length - 1);
				const sheet = d.path ? ` → ${d.path}` : "";
				summary = theme.fg("success", `${d.shots.length} shot(s) (${cuts} cut(s))${sheet}`);
			} else if (d.mode === "batch" && Array.isArray(d.items) && d.path) {
				summary = theme.fg("success", `${d.columns ?? "?"}x${d.rows ?? "?"} batch sheet (${d.items.length} items, ${d.width ?? "?"}x${d.height ?? "?"}) → ${d.path}`);
			} else if (d.mode === "batch" && typeof d.succeeded === "number" && Array.isArray(d.items)) {
				summary = theme.fg("success", `Inspected ${d.succeeded}/${d.items.length} item(s)`);
			} else if (Array.isArray(d.tiles) && d.path) {
				summary = theme.fg("success", `${d.columns ?? "?"}x${d.rows ?? "?"} ${d.beatAligned ? "beat strip" : "sheet"} (${d.width ?? "?"}x${d.height ?? "?"}) → ${d.path}`);
			} else if (Array.isArray(d.frames)) {
				summary = theme.fg("success", `Extracted ${d.frames.length} frame(s)` + (d.extractor ? ` (${d.extractor})` : ""));
			} else if (Array.isArray(d.items)) {
				summary = theme.fg("muted", `${d.items.length} media item(s)` + (d.partialAccess ? " [partial access]" : ""));
			} else if (Array.isArray(d.albums)) {
				summary = theme.fg("muted", `${d.albums.length} album(s)`);
			} else if (d.path) {
				summary = theme.fg("success", `${d.path} ${formatBytesShort(d.bytes)}`.trim());
			} else if (d.displayName && d.location) {
				summary = theme.fg("success", `Saved ${d.displayName} → ${d.location}`);
			} else if (d.kind) {
				const dim = d.width && d.height ? ` ${d.width}x${d.height}` : "";
				const dur = typeof d.durationMs === "number" && d.durationMs > 0 ? ` ${(d.durationMs / 1000).toFixed(1)}s` : "";
				summary = theme.fg("muted", `${d.kind}${dim}${dur}${d.isHdr ? " HDR" : ""}`);
			} else if (typeof d.stage === "string") {
				summary = theme.fg("muted", `${d.stage} ${d.progress ?? 0}%`);
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof MediaLibraryParams>, signal, onUpdate, ctx) {
			const endpointMap: Record<typeof params.action, string> = {
				list: "/app/media/list",
				albums: "/app/media/albums",
				inspect: "/app/media/inspect",
				exif: "/app/media/exif",
				frames: "/app/media/frames",
				strip: "/app/media/strip",
				import: "/app/media/import",
				save: "/app/media/save",
				analyze_audio: "/app/media/analyze_audio",
				contact_sheet: "/app/media/contact_sheet",
				scene_cuts: "/app/media/scene_cuts",
				scan: "/app/media/scan",
			};
			const endpoint = endpointMap[params.action];
			if (!endpoint) throw new Error(`Unsupported media_library action: ${String(params.action)}`);
			const rawRes = await bridgeCall<Record<string, unknown>>(
				endpoint,
				withRequestCwd(params as unknown as Record<string, unknown>, ctx),
				signal,
				params.async ? 30_000 : 180_000,
			);
			let payload = rawRes;
			if ((params.action === "frames" || params.action === "save") && typeof rawRes.jobId === "string" && typeof rawRes.status === "string") {
				const label = params.action === "save" ? "Gallery save" : "Frames";
				try {
					const done = await waitForJob(rawRes.jobId, {
						signal,
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `${label}: ${st.progress}% (${st.stage})`);
							onUpdate?.({
								content: [{ type: "text", text: `${label} (${st.stage}): ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					payload = done.output ?? (done as unknown as Record<string, unknown>);
				} finally {
					ctx?.ui?.setStatus("android_media", undefined);
				}
			}
			const images: InlineImageContent[] = [];
			if (params.inlineImage) {
				const candidatePaths: Array<string | undefined> = [];
				if (params.action === "frames" && Array.isArray(payload.frames)) {
					for (const entry of (payload.frames as Array<Record<string, unknown>>).slice(0, 4)) {
						candidatePaths.push(typeof entry.path === "string" ? entry.path : undefined);
					}
				} else if (
					(params.action === "strip" || params.action === "contact_sheet" || params.action === "scene_cuts") &&
					typeof payload.path === "string"
				) {
					candidatePaths.push(payload.path);
				}
				if (candidatePaths.length > 0) {
					const loaded = await collectInlineImages(candidatePaths, 4);
					images.push(...loaded.images);
					payload = withInlineSkipWarnings(payload, loaded.skipReasons);
				}
			}
			return buildResultWithImages(payload, images);
		},
	});

	const collectVideoVerifyImagePaths = (payload: Record<string, unknown>): Array<string | undefined> => {
		const paths: Array<string | undefined> = [];
		const pushFrameEntries = (entries: unknown) => {
			if (!Array.isArray(entries)) return;
			for (const fr of entries as Array<Record<string, unknown>>) {
				if (typeof fr?.cropPath === "string") paths.push(fr.cropPath);
				if (typeof fr?.path === "string") paths.push(fr.path);
			}
		};
		if (payload.snapshot === true || payload.mode === "snapshot") {
			if (typeof payload.stripPath === "string") paths.push(payload.stripPath);
			if (typeof payload.path === "string") paths.push(payload.path);
			pushFrameEntries(payload.frames);
		}
		for (const key of ["verifyFrames", "sampleFrames"] as const) {
			const raw = payload[key];
			if (!raw || typeof raw !== "object") continue;
			if (Array.isArray(raw)) {
				pushFrameEntries(raw);
				continue;
			}
			const block = raw as Record<string, unknown>;
			if (typeof block.stripPath === "string") paths.push(block.stripPath);
			pushFrameEntries(block.frames);
		}
		if (paths.length === 0 && typeof payload.previewImagePath === "string") {
			paths.push(payload.previewImagePath);
		}
		return Array.from(new Set(paths.filter((p): p is string => typeof p === "string" && p.length > 0)));
	};

	const INCLUDABLE_COMPOSE_FIELDS = [
		"clips",
		"overlays",
		"audioTracks",
		"videoTracks",
		"audio",
		"colorGrade",
		"output",
		"primaryLayout",
		"beatSync",
	] as const;

	pi.registerTool({
		name: "video_compose",
		label: "Video Compose",
		description: "Hardware video/audio editor via Media3 Transformer 1.11.1: project/.pi-doc.json + patch, dryRun/validate, snapshot/verifyFrames, quality ladder, beatSync, 22 transitions, color grading/LUT/GLSL, rich CJK/karaoke overlays, and 2-pass LUFS mastering.",
		promptSnippet: "Edit, grade, beat-sync, patch projects, snapshot/verify frames, burn CJK/karaoke overlays, master audio, and encode video/audio",
		promptGuidelines: [
			"Use video_compose with project='film.pi-doc.json' + patch={...} for multi-round edits; iterate fast via output.quality='draft' (540p/24fps), dryRun=true, snapshot=ms, and verifyFrames={strip:true,luma:true} + inlineImage=true.",
			"In video_compose overlays, prefer attachToClip + offsetMs and anchor + insetPx + safeArea='reels'|'title' over hand-calculated NDC; use transmuxVideo=true for lossless concat/audio-swap.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		executionMode: "sequential",
		defaultActive: initial.has("video_engine"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: VideoComposeParams,
		outputSchema: VideoComposeOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof VideoComposeParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["lut", "project", "saveProject", "dumpProject"]);
			// Bridge `@file.json` string references on typed array/object fields into `*File` aliases so strict JSON Schema validation passes cleanly.
			for (const field of INCLUDABLE_COMPOSE_FIELDS) {
				const val = obj[field];
				if (typeof val === "string" && val.trim().length > 0) {
					obj[`${field}File`] = stripAtPrefix(val);
					delete obj[field];
				}
			}
			if (Array.isArray(obj.clips)) {
				obj.clips = obj.clips.map((c) =>
					c && typeof c === "object" ? normalizePathFields(c as Record<string, unknown>, ["source", "lut"]) : c,
				);
			}
			if (Array.isArray(obj.videoTracks)) {
				obj.videoTracks = obj.videoTracks.map((vt) => {
					if (!vt || typeof vt !== "object") return vt;
					const nextVt = normalizePathFields(vt as Record<string, unknown>, ["source", "lut"]);
					if (Array.isArray(nextVt.clips)) {
						nextVt.clips = nextVt.clips.map((c) =>
							c && typeof c === "object" ? normalizePathFields(c as Record<string, unknown>, ["source", "lut"]) : c,
						);
					}
					return nextVt;
				});
			}
			if (Array.isArray(obj.overlays)) {
				obj.overlays = obj.overlays.map((ov) => {
					if (!ov || typeof ov !== "object") return ov;
					const nextOv = normalizePathFields(ov as Record<string, unknown>, ["source", "fontPath"]);
					if (Array.isArray(nextOv.runs)) {
						nextOv.runs = nextOv.runs.map((r) =>
							r && typeof r === "object" ? normalizePathFields(r as Record<string, unknown>, ["fontPath"]) : r,
						);
					}
					return nextOv;
				});
			}
			if (Array.isArray(obj.audioTracks)) {
				obj.audioTracks = obj.audioTracks.map((t) =>
					t && typeof t === "object" ? normalizePathFields(t as Record<string, unknown>, ["source"]) : t,
				);
			}
			if (obj.beatSync && typeof obj.beatSync === "object" && !Array.isArray(obj.beatSync)) {
				obj.beatSync = normalizePathFields(obj.beatSync as Record<string, unknown>, ["source"]);
			}
			if (obj.snapshot && typeof obj.snapshot === "object" && !Array.isArray(obj.snapshot)) {
				obj.snapshot = normalizePathFields(obj.snapshot as Record<string, unknown>, ["outputPath"]);
			}
			if (obj.output && typeof obj.output === "object") {
				const outObj = normalizePathFields(obj.output as Record<string, unknown>, ["path", "resumeFromPath", "exportAudioPath"]);
				if (typeof outObj.exportAudio === "string") {
					outObj.exportAudio = stripAtPrefix(outObj.exportAudio);
				} else if (outObj.exportAudio && typeof outObj.exportAudio === "object" && !Array.isArray(outObj.exportAudio)) {
					outObj.exportAudio = normalizePathFields(outObj.exportAudio as Record<string, unknown>, ["path"]);
				}
				if (
					outObj.previewOnly === undefined &&
					typeof outObj.path === "string" &&
					outObj.path.trim().toLowerCase().endsWith(".pi-comp.json")
				) {
					outObj.previewOnly = true;
				}
				obj.output = outObj;
			}
			return obj as Static<typeof VideoComposeParams>;
		},
		renderCall(args, theme) {
			const clipCount = Array.isArray(args?.clips) ? args.clips.length : 0;
			const label =
				clipCount > 0
					? `${clipCount} clip(s)`
					: args?.project
						? String(args.project)
						: (args as Record<string, unknown>)?.clipsFile
							? String((args as Record<string, unknown>).clipsFile)
							: "project";
			const modeTag = args?.snapshot !== undefined
				? " [snapshot]"
				: args?.dumpOnly
					? " [dump]"
					: args?.validate
						? " [validate]"
						: args?.dryRun || args?.output?.dryRun
							? " [dry-run]"
							: args?.output?.previewOnly
								? " [draft]"
								: args?.output?.quality === "draft" || args?.output?.quality === 1
									? " [draft 540p]"
									: "";
			const out = args?.output?.path ? ` → ${args.output.path}` : "";
			return textComponent([`${theme.bold("video_compose")} ${theme.fg("accent", `${label}${modeTag}`)}${theme.fg("muted", out)}`]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", typeof d.stage === "string" ? `${d.stage} ${d.progress ?? 0}%` : "done");
			if (d.snapshot === true || d.mode === "snapshot") {
				const count = typeof d.count === "number" ? d.count : Array.isArray(d.frames) ? d.frames.length : 1;
				if (count <= 1 && d.path) {
					summary = theme.fg("success", `Snapshot @${d.requestedMs ?? 0}ms (${d.width ?? "?"}x${d.height ?? "?"}) → ${d.path}`);
				} else {
					summary = theme.fg("success", `Snapshot ${count} frame(s)${d.stripPath ? ` → ${d.stripPath}` : ""}`);
				}
			} else if (d.dumpOnly === true || d.dumped === true) {
				summary = theme.fg("success", `Dumped project → ${d.dumpedProject ?? d.path ?? ""}`);
			} else if (d.validate === true) {
				const ok = d.valid === true;
				summary = ok
					? theme.fg("success", "Validate OK (0 issues)")
					: theme.fg("warning", `Validate failed: ${d.issueCount ?? 0} issue(s)`);
			} else if (d.dryRun === true) {
				const dim = d.width && d.height ? `${d.width}x${d.height} ` : "";
				const dur = typeof d.durationMs === "number" && d.durationMs > 0 ? `${(d.durationMs / 1000).toFixed(1)}s ` : "";
				const mime = typeof d.effectiveVideoMime === "string" ? `${d.effectiveVideoMime} ` : "";
				summary = theme.fg("success", `Dry-run OK ${dim}${dur}${mime}`.trim());
			} else if (d.path) {
				const prefix = d.previewOnly ? "Live draft " : d.quality === "draft" ? "Draft " : "";
				const dim = d.width && d.height ? `${d.width}x${d.height} ` : "";
				const dur = typeof d.durationMs === "number" && d.durationMs > 0 ? `${(d.durationMs / 1000).toFixed(1)}s ` : "";
				const lufs = typeof d.outputLufs === "number" ? `${d.outputLufs.toFixed(1)} LUFS ` : "";
				summary = theme.fg("success", `${prefix}${dim}${dur}${lufs}${formatBytesShort(d.bytes)} → ${d.path}`.trim());
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof VideoComposeParams>, signal, onUpdate, ctx) {
			const needsLongPreJob =
				params.snapshot !== undefined ||
				params.beatSync !== undefined ||
				params.validate === true ||
				params.dryRun === true;
			const started = await bridgeCall<Record<string, unknown>>(
				"/app/video/compose",
				withRequestCwd(params as unknown as Record<string, unknown>, ctx),
				signal,
				needsLongPreJob ? 60_000 : 30_000,
			);
			if (
				started.dryRun === true ||
				started.validate === true ||
				started.previewOnly === true ||
				started.snapshot === true ||
				started.mode === "snapshot" ||
				started.dumpOnly === true ||
				started.dumped === true ||
				typeof started.jobId !== "string"
			) {
				let payload = started;
				const images: InlineImageContent[] = [];
				if (params.inlineImage) {
					const paths = collectVideoVerifyImagePaths(payload);
					if (paths.length > 0) {
						const loaded = await collectInlineImages(paths, 4);
						images.push(...loaded.images);
						payload = withInlineSkipWarnings(payload, loaded.skipReasons);
					}
				}
				return buildResultWithImages(payload, images);
			}
			const estDurationMs = (params.clips ?? []).reduce((sum, c) => sum + (c.durationMs ?? 30_000), 0);
			try {
				const done = await waitForJob(started.jobId, {
					signal,
					maxWaitMs: computeRenderMaxWaitMs(estDurationMs),
					onProgress: (st) => {
						ctx?.ui?.setStatus("android_media", `Media3 ${st.stage}: ${st.progress}%`);
						onUpdate?.({
							content: [{ type: "text", text: `Media3 ${st.stage}: ${st.progress}%` }],
							details: st as unknown as Record<string, unknown>,
						});
					},
				});
				let payload = done.output ?? (done as unknown as Record<string, unknown>);
				const images: InlineImageContent[] = [];
				if (params.inlineImage) {
					const paths = collectVideoVerifyImagePaths(payload);
					if (paths.length > 0) {
						const loaded = await collectInlineImages(paths, 4);
						images.push(...loaded.images);
						payload = withInlineSkipWarnings(payload, loaded.skipReasons);
					}
				}
				return buildResultWithImages(payload, images);
			} finally {
				ctx?.ui?.setStatus("android_media", undefined);
			}
		},
	});

	pi.registerTool({
		name: "android_shizuku",
		label: "Shizuku Shell",
		description: "Run privileged Android shell commands (ADB/root) via Shizuku, list installed packages, or read system properties.",
		promptSnippet: "Run privileged Android shell commands, list packages, or read system properties via Shizuku",
		promptGuidelines: [
			"Use android_shizuku only for Android OS commands needing ADB/root privileges (pm, am, dumpsys, settings, input, logcat); prefer action=\"packages\" or \"prop\" for structured queries.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("shizuku_shell"),
		annotations: { readOnlyHint: false, destructiveHint: true, openWorldHint: true },
		parameters: ShizukuParams,
		outputSchema: ShizukuOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof ShizukuParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["cwd"]);
			if (!obj.action) obj.action = "exec";
			return obj as Static<typeof ShizukuParams>;
		},
		renderCall(args, theme) {
			const act = typeof args?.action === "string" ? args.action : "exec";
			const detail = act === "exec" ? String(args?.command ?? "").slice(0, 72) : act === "prop" ? String(args?.key ?? "") : String(args?.filter ?? "");
			return textComponent([`${theme.bold("android_shizuku")} ${theme.fg("accent", act)}${detail ? ` ${theme.fg("muted", detail)}` : ""}`]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", typeof d.stage === "string" ? `${d.stage} ${d.progress ?? 0}%` : "ok");
			if (typeof d.exitCode === "number") {
				const tone = d.exitCode === 0 ? "success" : "error";
				const dur = typeof d.durationMs === "number" ? ` (${d.durationMs}ms)` : "";
				summary = theme.fg(tone, `exit=${d.exitCode} uid=${d.uid ?? "?"}${dur}`);
			} else if (Array.isArray(d.packages)) {
				summary = theme.fg("muted", `${d.packages.length} package(s)`);
			} else if (typeof d.key === "string") {
				summary = theme.fg("muted", `${d.key}=${d.value ?? ""}`);
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof ShizukuParams>, signal, onUpdate, ctx) {
			const action = params.action ?? "exec";
			if (action === "status") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/status", {}, signal, 10_000);
				return buildResultWithImages(res, []);
			}
			if (action === "packages") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/packages", params as unknown as Record<string, unknown>, signal, 20_000);
				return buildResultWithImages(res, []);
			}
			if (action === "prop") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/prop", params as unknown as Record<string, unknown>, signal, 10_000);
				return buildResultWithImages(res, []);
			}
			const reqTimeout = Math.max(35_000, Math.min((params.timeoutMs ?? 30_000) + 10_000, 120_000));
			const res = await bridgeCall<Record<string, unknown>>(
				"/app/shizuku/exec",
				params as unknown as Record<string, unknown>,
				signal,
				params.async || (params.timeoutMs ?? 30_000) > 30_000 ? 30_000 : reqTimeout,
			);
			if (typeof res.jobId === "string" && typeof res.status === "string") {
				try {
					const done = await waitForJob(res.jobId, {
						signal,
						maxWaitMs: Math.max(60_000, (params.timeoutMs ?? 300_000) + 30_000),
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `Shizuku (${st.stage}): ${st.progress}%`);
							onUpdate?.({
								content: [{ type: "text", text: `Shizuku (${st.stage}): ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					const payload = done.output ?? (done as unknown as Record<string, unknown>);
					return buildResultWithImages(payload, []);
				} finally {
					ctx?.ui?.setStatus("android_media", undefined);
				}
			}
			return buildResultWithImages(res, []);
		},
	});

	const normalizeRenderAudioArg = (audioVal: unknown): unknown => {
		if (typeof audioVal === "string") return stripAtPrefix(audioVal);
		if (audioVal && typeof audioVal === "object" && !Array.isArray(audioVal)) {
			return normalizePathFields(audioVal as Record<string, unknown>, ["source", "path"]);
		}
		return audioVal;
	};

	const registerDeferredTools = (exposure: "deferred" | "hidden") => {
		pi.registerTool({
			name: "web_browser",
			label: "Headless WebView Browser",
			description: "Control persistent headless WebView browser sessions (1 CSS px = 1 px viewport): open URLs, run JS, click/type/scroll, extract DOM, capture screenshots (or fullPage), export PDF, inspect network/cookies, and close.",
			promptSnippet: "Control persistent headless WebView browser sessions",
			promptGuidelines: [
				"Start with web_browser(action=\"open\", url=...); subsequent actions default to the most recently active session when sessionId is omitted, and call action=\"close\" when finished.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
			executionMode: "sequential",
			annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
			parameters: WebBrowserParams,
			outputSchema: WebOutputSchema,
			prepareArguments(raw) {
				if (!raw || typeof raw !== "object") return raw as Static<typeof WebBrowserParams>;
				return normalizePathFields(raw as Record<string, unknown>, ["outputPath", "htmlPath", "url"]) as Static<typeof WebBrowserParams>;
			},
			renderCall(args, theme) {
				const action = typeof args?.action === "string" ? args.action : "…";
				const target = args?.url ?? args?.selector ?? args?.sessionId ?? "";
				return textComponent([`${theme.bold("web_browser")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 64))}` : ""}`]);
			},
			renderResult(result, opts, theme) {
				const d = (result.details ?? {}) as Record<string, unknown>;
				let summary = theme.fg("muted", "ok");
				if (d.path) summary = theme.fg("success", `${d.path} ${formatBytesShort(d.bytes)}`.trim());
				else if (d.title || d.url) summary = theme.fg("muted", `${d.title ? `${d.title} — ` : ""}${d.url ?? ""}`.slice(0, 88));
				return renderResultWithExpand(summary, result, opts, theme);
			},
			async execute(_toolCallId, params: Static<typeof WebBrowserParams>, signal, _onUpdate, ctx) {
				const endpointMap: Record<typeof params.action, string> = {
					open: "/app/browser/open",
					eval: "/app/browser/eval",
					click: "/app/browser/click",
					type: "/app/browser/type",
					scroll: "/app/browser/scroll",
					extract: "/app/browser/extract",
					screenshot: "/app/browser/screenshot",
					pdf: "/app/browser/pdf",
					network: "/app/browser/network",
					cookies: "/app/browser/cookies",
					close: "/app/browser/close",
					sessions: "/app/browser/sessions",
				};
				const endpoint = endpointMap[params.action];
				if (!endpoint) throw new Error(`Unsupported web_browser action: ${String(params.action)}`);
				let res = await bridgeCall<Record<string, unknown>>(
					endpoint,
					withRequestCwd(params as unknown as Record<string, unknown>, ctx),
					signal,
					60_000,
				);
				const images: InlineImageContent[] = [];
				if (params.action === "screenshot" && params.inlineImage) {
					const loaded = await collectInlineImages([typeof res.path === "string" ? res.path : undefined], 1);
					images.push(...loaded.images);
					res = withInlineSkipWarnings(res, loaded.skipReasons);
				}
				return buildResultWithImages(res, images);
			},
		});

		pi.registerTool({
			name: "web_render",
			label: "WebView Video/Image/PDF Render",
			description: "Render HTML/SVG/Canvas/WebGL, offline card templates (title/chapter/lower_third/quote/credit), or URLs offscreen via GPU WebView to PNG/JPG/WebP, batch items[], CFR MP4, DOM extract, or PDF.",
			promptSnippet: "Render HTML/templates/Canvas/WebGL or URLs to PNG/JPG/WebP, batch cards, MP4, DOM extract, or PDF",
			promptGuidelines: [
				"Use web_render with template='title'|'chapter'|'lower_third'|'quote'|'credit' (single or items[]) for offline title cards; default dpr=1.0, and pass sampleFrames + inlineImage=true to verify video renders.",
				"Use web_render only for HTML/CSS/SVG/Canvas/WebGL rendering (never to edit existing videos; prefer shader_render for GPU presets). For MP4 animation, define window.__renderAt(timeMs) and set requireHardware=true for WebGL.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
			executionMode: "sequential",
			annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
			parameters: WebRenderParams,
			outputSchema: WebOutputSchema,
			prepareArguments(raw) {
				if (!raw || typeof raw !== "object") return raw as Static<typeof WebRenderParams>;
				const obj = normalizePathFields(raw as Record<string, unknown>, ["htmlPath", "outputPath", "url"]);
				if (!Array.isArray(obj.items) && Array.isArray(obj.batch)) {
					obj.items = obj.batch;
					delete obj.batch;
				}
				if (typeof obj.format === "string" && obj.format.toLowerCase() === "jpeg") obj.format = "jpg";
				if ("audio" in obj) obj.audio = normalizeRenderAudioArg(obj.audio);
				else if ("audioTrack" in obj) {
					obj.audio = normalizeRenderAudioArg(obj.audioTrack);
					delete obj.audioTrack;
				}
				const normalizeBatchItems = (arr: unknown[]) =>
					arr.map((it) =>
						it && typeof it === "object"
							? normalizePathFields(it as Record<string, unknown>, ["htmlPath", "outputPath", "url"])
							: it,
					);
				if (Array.isArray(obj.items)) obj.items = normalizeBatchItems(obj.items);
				if (Array.isArray(obj.batch)) obj.batch = normalizeBatchItems(obj.batch);
				if (Array.isArray(obj.frames)) {
					obj.frames = obj.frames.map((fr) =>
						fr && typeof fr === "object"
							? normalizePathFields(fr as Record<string, unknown>, ["outputPath"])
							: fr,
					);
				}
				return obj as Static<typeof WebRenderParams>;
			},
			renderCall(args, theme) {
				const batchList = Array.isArray(args?.items) && args.items.length > 0
					? args.items
					: Array.isArray(args?.batch) && args.batch.length > 0
						? args.batch
						: null;
				const mode = batchList
					? `batch(${batchList.length})`
					: Array.isArray(args?.frames) && args.frames.length > 0
						? `frames(${args.frames.length})`
						: typeof args?.mode === "string"
							? args.mode
							: args?.template
								? `template:${args.template}`
								: args?.format === "png" || args?.format === "jpg" || args?.format === "jpeg" || args?.format === "webp"
									? "image"
									: args?.format === "pdf"
										? "pdf"
										: args?.url
											? "extract"
											: "video";
				const src = String(args?.url ?? args?.htmlPath ?? args?.template ?? (batchList ? `${batchList.length} cards` : "(inline html)"));
				return textComponent([`${theme.bold("web_render")} ${theme.fg("accent", mode)} ${theme.fg("muted", src.slice(0, 60))}`]);
			},
			renderResult(result, opts, theme) {
				const d = (result.details ?? {}) as Record<string, unknown>;
				let summary = theme.fg("muted", typeof d.stage === "string" ? `${d.stage} ${d.progress ?? 0}%` : (d.title ? String(d.title).slice(0, 72) : "done"));
				if (d.mode === "batch" && Array.isArray(d.items)) {
					summary = theme.fg("success", `batch ${d.items.length} card(s) rendered`);
				} else if (d.mode === "frames" && Array.isArray(d.frames)) {
					summary = theme.fg("success", `captured ${d.frames.length} frame(s) (${d.width ?? "?"}x${d.height ?? "?"})`);
				} else if (d.path) {
					summary = theme.fg("success", `${d.mode ?? "out"} ${formatBytesShort(d.bytes)} → ${d.path}`.trim());
				}
				return renderResultWithExpand(summary, result, opts, theme);
			},
			async execute(_toolCallId, params: Static<typeof WebRenderParams>, signal, onUpdate, ctx) {
				const started = await bridgeCall<JobStatus>(
					"/app/render/web",
					withRequestCwd(params as unknown as Record<string, unknown>, ctx),
					signal,
					30_000,
				);
				try {
					const done = await waitForJob(started.jobId, {
						signal,
						maxWaitMs: computeRenderMaxWaitMs(params.durationMs),
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `WebView ${st.stage}: ${st.progress}%`);
							onUpdate?.({
								content: [{ type: "text", text: `WebView render (${st.stage}): ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					let payload = done.output ?? (done as unknown as Record<string, unknown>);
					const images: InlineImageContent[] = [];
					if (params.inlineImage) {
						const candidatePaths: Array<string | undefined> = [];
						if (payload.mode === "batch" && Array.isArray(payload.items)) {
							for (const it of (payload.items as Array<Record<string, unknown>>).slice(0, 4)) {
								if (typeof it.path === "string") candidatePaths.push(it.path);
							}
						} else if (payload.mode === "frames" && Array.isArray(payload.frames)) {
							for (const fr of (payload.frames as Array<Record<string, unknown>>).slice(0, 4)) {
								if (typeof fr.path === "string") candidatePaths.push(fr.path);
							}
						} else if (payload.mode === "video") {
							candidatePaths.push(...collectVideoVerifyImagePaths(payload));
						} else {
							const imgPath = typeof payload.path === "string"
								? payload.path
								: typeof payload.screenshotPath === "string"
									? payload.screenshotPath
									: undefined;
							candidatePaths.push(imgPath);
						}
						if (candidatePaths.length > 0) {
							const loaded = await collectInlineImages(candidatePaths, 4);
							images.push(...loaded.images);
							payload = withInlineSkipWarnings(payload, loaded.skipReasons);
						}
					}
					return buildResultWithImages(payload, images);
				} finally {
					ctx?.ui?.setStatus("android_media", undefined);
				}
			},
		});

		pi.registerTool({
			name: "shader_render",
			label: "GPU Shader Render",
			description: "Render GPU cinema presets, AGSL (API 33+), or zero-copy Media3 GLSL (API 28+) onto images or inputVideo (preserving audio, blendMode/opacity, multi-pass RenderEffect, GPU text overlays) to image or MP4.",
			promptSnippet: "Render GPU cinema presets or AGSL/GLSL shaders onto images or video with blendMode/opacity and text overlays",
			promptGuidelines: [
				"Use shader_render with built-in preset + inputVideo/inputImage + blendMode instead of hand-writing shaders; pass previewTimesMs + inlineImage=true for multi-timestamp GPU previews.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
			executionMode: "sequential",
			annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
			parameters: ShaderRenderParams,
			outputSchema: WebOutputSchema,
			prepareArguments(raw) {
				if (!raw || typeof raw !== "object") return raw as Static<typeof ShaderRenderParams>;
				const normalizePathMap = (mapVal: unknown): unknown => {
					if (!mapVal || typeof mapVal !== "object" || Array.isArray(mapVal)) return mapVal;
					const out: Record<string, unknown> = {};
					for (const [k, v] of Object.entries(mapVal as Record<string, unknown>)) {
						out[k] = stripAtPrefix(v);
					}
					return out;
				};
				const obj = normalizePathFields(raw as Record<string, unknown>, ["inputImage", "inputVideo", "outputPath"]);
				if (!Array.isArray(obj.previewTimesMs) && Array.isArray(obj.sampleFrames)) {
					obj.previewTimesMs = obj.sampleFrames;
					delete obj.sampleFrames;
				}
				if (typeof obj.format === "string" && obj.format.toLowerCase() === "jpeg") obj.format = "jpg";
				if ("audio" in obj) obj.audio = normalizeRenderAudioArg(obj.audio);
				else if ("audioTrack" in obj) {
					obj.audio = normalizeRenderAudioArg(obj.audioTrack);
					delete obj.audioTrack;
				}
				if ("inputImages" in obj) obj.inputImages = normalizePathMap(obj.inputImages);
				if ("inputBuffers" in obj) obj.inputBuffers = normalizePathMap(obj.inputBuffers);
				if (Array.isArray(obj.passes)) {
					obj.passes = obj.passes.map((pass) => {
						if (!pass || typeof pass !== "object") return pass;
						const nextPass = normalizePathFields(pass as Record<string, unknown>, ["inputImage"]);
						if ("inputImages" in nextPass) nextPass.inputImages = normalizePathMap(nextPass.inputImages);
						if ("inputBuffers" in nextPass) nextPass.inputBuffers = normalizePathMap(nextPass.inputBuffers);
						return nextPass;
					});
				}
				if (Array.isArray(obj.overlays)) {
					obj.overlays = obj.overlays.map((ov) =>
						ov && typeof ov === "object" ? normalizePathFields(ov as Record<string, unknown>, ["fontPath"]) : ov,
					);
				}
				return obj as Static<typeof ShaderRenderParams>;
			},
			renderCall(args, theme) {
				const presetTag = typeof args?.preset === "string"
					? `:${args.preset}`
					: args?.preset && typeof args.preset === "object" && typeof args.preset.preset === "string"
						? `:${args.preset.preset}`
						: "";
				const mode = args?.inputVideo
					? `video${presetTag}`
					: Array.isArray(args?.previewTimesMs) && args.previewTimesMs.length > 0
						? `preview(${args.previewTimesMs.length})${presetTag}`
						: `${typeof args?.mode === "string" ? args.mode : args?.format === "mp4" ? "video" : "image"}${presetTag}`;
				const dim = args?.width && args?.height ? `${args.width}x${args.height}` : args?.inputVideo ? String(args.inputVideo).slice(0, 48) : "1080x1920";
				return textComponent([`${theme.bold("shader_render")} ${theme.fg("accent", mode)} ${theme.fg("muted", dim)}`]);
			},
			renderResult(result, opts, theme) {
				const d = (result.details ?? {}) as Record<string, unknown>;
				let summary = theme.fg("muted", typeof d.stage === "string" ? `${d.stage} ${d.progress ?? 0}%` : "done");
				if (d.mode === "preview_batch" && Array.isArray(d.frames)) {
					summary = theme.fg("success", `preview ${d.frames.length} frame(s) (${d.width ?? "?"}x${d.height ?? "?"})`);
				} else if (d.path) {
					summary = theme.fg("success", `${d.width ?? ""}x${d.height ?? ""} ${formatBytesShort(d.bytes)} → ${d.path}`.trim());
				}
				return renderResultWithExpand(summary, result, opts, theme);
			},
			async execute(_toolCallId, params: Static<typeof ShaderRenderParams>, signal, onUpdate, ctx) {
				const started = await bridgeCall<JobStatus>(
					"/app/render/shader",
					withRequestCwd(params as unknown as Record<string, unknown>, ctx),
					signal,
					30_000,
				);
				try {
					const done = await waitForJob(started.jobId, {
						signal,
						maxWaitMs: computeRenderMaxWaitMs(params.durationMs),
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `Shader ${st.stage}: ${st.progress}%`);
							onUpdate?.({
								content: [{ type: "text", text: `Shader render (${st.stage}): ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					let payload = done.output ?? (done as unknown as Record<string, unknown>);
					const images: InlineImageContent[] = [];
					if (params.inlineImage) {
						const candidatePaths: Array<string | undefined> = [];
						if (payload.mode === "preview_batch" && Array.isArray(payload.frames)) {
							for (const fr of (payload.frames as Array<Record<string, unknown>>).slice(0, 4)) {
								if (typeof fr.path === "string") candidatePaths.push(fr.path);
							}
						} else if (payload.mode === "video") {
							candidatePaths.push(...collectVideoVerifyImagePaths(payload));
						} else if (typeof payload.path === "string") {
							candidatePaths.push(payload.path);
						}
						if (candidatePaths.length > 0) {
							const loaded = await collectInlineImages(candidatePaths, 4);
							images.push(...loaded.images);
							payload = withInlineSkipWarnings(payload, loaded.skipReasons);
						}
					}
					return buildResultWithImages(payload, images);
				} finally {
					ctx?.ui?.setStatus("android_media", undefined);
				}
			},
		});
	};

	let lastKnownUsable = new Set<string>(initial);
	let deferredVisible = initial.has("gpu_renderer");
	registerDeferredTools(deferredVisible ? "deferred" : "hidden");

	// Interactive slash command for inspecting/managing the native Android bridge directly.
	pi.registerCommand("android-bridge", {
		description: "Inspect Android native bridge status, active media/GPU jobs, or close headless browsers",
		getArgumentCompletions(prefix) {
			const subs = [
				{ value: "status", label: "status", description: "Show Android bridge capabilities & Shizuku status" },
				{ value: "jobs", label: "jobs", description: "List recent/active background render & Shizuku jobs" },
				{ value: "cancel", label: "cancel <jobId>", description: "Cancel a running background media/GPU/Shizuku job" },
				{ value: "close-browsers", label: "close-browsers", description: "Close all active headless WebView sessions" },
				{ value: "unbind-shizuku", label: "unbind-shizuku", description: "Unbind the Shizuku UserService" },
			];
			const p = prefix.trim().toLowerCase();
			return p ? subs.filter((s) => s.value.startsWith(p)) : subs;
		},
		async handler(args, ctx) {
			const parts = args.trim().split(/\s+/).filter(Boolean);
			const sub = (parts[0] ?? "status").toLowerCase();
			try {
				if (sub === "jobs") {
					const res = await bridgeCall<{ jobs: JobStatus[] }>("/app/jobs", { limit: 15 }, undefined, 5_000);
					const list = res.jobs ?? [];
					const summary = list.length === 0
						? "No background media/GPU jobs."
						: list.map((j) => `${j.jobId} [${j.status}] ${j.progress}% (${j.stage})`).join("\n");
					ctx.ui.notify(summary, "info");
				} else if (sub === "cancel" && parts[1]) {
					const res = await bridgeCall("/app/jobs/cancel", { jobId: parts[1] }, undefined, 5_000);
					ctx.ui.notify(`Cancelled ${parts[1]}: ${JSON.stringify(res)}`, "info");
				} else if (sub === "close-browsers") {
					const res = await bridgeCall<{ closed: number }>("/app/browser/close_all", {}, undefined, 5_000);
					ctx.ui.notify(`Closed ${res.closed ?? 0} headless browser session(s).`, "info");
				} else if (sub === "unbind-shizuku") {
					await bridgeCall("/app/shizuku/unbind", {}, undefined, 5_000);
					ctx.ui.notify("Shizuku UserService unbound.", "info");
				} else {
					const health = await bridgeHealth();
					if (!health) {
						ctx.ui.notify("Android local bridge is not reachable.", "warning");
						return;
					}
					const caps = health.capabilities.map((c) => `${c.id}: ${c.usable ? "ON" : "off"}`).join(" · ");
					ctx.ui.notify(`Android Bridge v${health.version} (API ${health.sdkInt})\n${caps}`, "info");
				}
			} catch (err) {
				ctx.ui.notify(err instanceof Error ? err.message : String(err), "error");
			}
		},
	});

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
		if (live !== null) {
			lastKnownUsable = live;
			syncActiveTools(live);
		} else {
			// Transient health timeout: retain last known capabilities instead of wiping all tools.
			const snapshot = await loadInitialUsableCapabilities();
			syncActiveTools(snapshot ?? lastKnownUsable);
		}
		// Pi already renders active tools' promptSnippet / promptGuidelines and deferred namespace
		// instructions automatically; keep systemPromptOptions free of duplicate tool summaries.
		const sections = (event as { systemPromptOptions?: { sections?: Record<string, string> } })
			.systemPromptOptions?.sections;
		if (sections && "android_media" in sections) delete sections.android_media;
		return undefined;
	});

	pi.on("session_shutdown", async () => {
		await bridgeCall("/app/browser/close_all", {}, undefined, 3_000).catch(() => {});
	});
}
