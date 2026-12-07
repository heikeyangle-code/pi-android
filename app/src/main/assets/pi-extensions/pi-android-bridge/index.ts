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

const GenericResultSchema = Type.Object(
	{},
	{ additionalProperties: true, description: "Structured JSON result object from Android native bridge" },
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
			"import",
			"save",
		] as const),
		source: Type.Optional(Type.String({ description: "path or content:// URI" })),
		sources: Type.Optional(Type.Array(Type.String(), { description: "inspect/frames/contact_sheet: batch multiple videos/images (4-way parallel inspect, batch frames, or 1..64 numbered grid)" })),
		items: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "frames: [{source, timestampsMs?, intervalMs?, exact?, maxWidth?, format?, quality?}] multi-source per-source timestamps in one call" })),
		project: Type.Optional(Type.String({ description: "inspect/analyze_audio: optional .pi-doc.json manifest path to cache asset metadata & full beats/onsets on disk" })),
		type: Type.Optional(StringEnum(["all", "video", "image", "audio"] as const)),
		query: Type.Optional(Type.String()),
		album: Type.Optional(Type.String()),
		limit: Type.Optional(Type.Number()),
		offset: Type.Optional(Type.Number()),
		sortBy: Type.Optional(StringEnum(["dateModified", "dateAdded", "dateTaken", "name", "size", "duration"] as const, { description: "list: sort field (def dateModified)" })),
		sortOrder: Type.Optional(StringEnum(["desc", "asc"] as const, { description: "list: sort direction (def desc)" })),
		stripAll: Type.Optional(Type.Boolean({ description: "exif: strip GPS/device tags + XMP" })),
		tags: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "exif write map (artist,copyright,userComment,description,software,dateTime,make,model,orientation; full UTF-8/CJK stored via standard XMP on JPEG/PNG/WebP)" })),
		outputPath: Type.Optional(Type.String()),
		outputDir: Type.Optional(Type.String({ description: "frames/import: target directory (used by import when destPath is omitted)" })),
		destPath: Type.Optional(Type.String({ description: "import: workspace dest path; save: target filename (or album/filename)" })),
		displayName: Type.Optional(Type.String({ description: "save: gallery filename (aliases: fileName, destPath basename)" })),
		timestampsMs: Type.Optional(Type.Array(Type.Number())),
		strictTimestamps: Type.Optional(Type.Boolean({ description: "frames: fail on out-of-range timestamps instead of clamping with warning (def false)" })),
		failOnMissing: Type.Optional(Type.Boolean({ description: "frames: fail explicitly if any requested frame cannot be decoded (def false)" })),
		intervalMs: Type.Optional(Type.Number({ description: "frames: sample step ms" })),
		thumbnail: Type.Optional(Type.Boolean({ description: "frames: smart thumbnail" })),
		exact: Type.Optional(Type.Boolean({ description: "exact frame seek (frames/strip/contact_sheet/scene_cuts)" })),
		async: Type.Optional(Type.Boolean({ description: "frames/save: run as background job with progress" })),
		maxWidth: Type.Optional(Type.Number()),
		format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const)),
		quality: Type.Optional(Type.Number({ description: "1..100" })),
		inlineImage: Type.Optional(Type.Boolean({ description: "attach output image(s) as ImageContent (frames/strip/contact_sheet/scene_cuts)" })),
		buckets: Type.Optional(Type.Number({ description: "strip: frame count across timeline 2..48 (def 12)" })),
		beatAligned: Type.Optional(Type.Boolean({ description: "strip: align tiles to detected audio beats (def false)" })),
		measureLuma: Type.Optional(Type.Boolean({ description: "strip: include Rec.709 luma & center-black-square diagnostics per tile" })),
		columns: Type.Optional(Type.Number({ description: "strip/contact_sheet/scene_cuts: 1..12" })),
		rows: Type.Optional(Type.Number({ description: "contact_sheet: 1..8 (def 4)" })),
		tileWidth: Type.Optional(Type.Number({ description: "strip/contact_sheet/scene_cuts: px (def 320, batch/strip def 240)" })),
		showTimestamps: Type.Optional(Type.Boolean({ description: "strip/contact_sheet/scene_cuts: draw compact corner timestamp/index label (def true)" })),
		framesPerSource: Type.Optional(Type.Number({ description: "contact_sheet(sources): frames per video 1..4 (def 1)" })),
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		computeBeats: Type.Optional(Type.Boolean({ description: "analyze_audio: BPM/beats (def true)" })),
		summary: Type.Optional(Type.Boolean({ description: "analyze_audio: compact output omitting raw beatsMs/onsetsMs/waveform (def true; pass summary=false or includeBeats=true for full arrays, or project='film.pi-doc.json' to cache full arrays on disk)" })),
		maxBeats: Type.Optional(Type.Number({ description: "analyze_audio: return up to N beatsMs" })),
		maxOnsets: Type.Optional(Type.Number({ description: "analyze_audio: return up to N onsetsMs" })),
		speechDetectionMode: Type.Optional(StringEnum(["auto", "energy"] as const, { description: "analyze_audio: auto (music-aware spectral+syllabic VAD, def) or energy (raw threshold)" })),
		threshold: Type.Optional(Type.Number({ description: "scene_cuts: 0.10..0.90 (def 0.36)" })),
		sampleIntervalMs: Type.Optional(Type.Number({ description: "scene_cuts: sampling step ms (def auto)" })),
		maxSamples: Type.Optional(Type.Number({ description: "scene_cuts: max sampled frames (def 180)" })),
		minShotDurationMs: Type.Optional(Type.Number({ description: "scene_cuts: min shot ms (def 800)" })),
		contactSheet: Type.Optional(Type.Boolean({ description: "scene_cuts: also render shot grid" })),
	},
	{
		additionalProperties: true,
		description:
			"Extra tuning: fileName/name (save), showLabels/timestamps (contact_sheet/strip), includeBeats/includeOnsets/includeWaveform/silenceThresholdDb(-38)/minSilenceMs(350)/paddingMs(60)/waveformBuckets(96) (analyze_audio).",
	},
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

// Deduplicated compact array/object nodes (0 anyOf, ~5x fewer tokens than inlining full sub-objects 4x)
const KeyframesArray = Type.Array(Type.Record(Type.String(), Type.Any()), {
	description: "[{timeMs,x?,y?,scale?,scaleX?,scaleY?,alpha?,rotation?,easing?}]",
});
const GainKeyframesArray = Type.Array(Type.Record(Type.String(), Type.Any()), {
	description: "[{timeMs,gain}] (0..4)",
});
const BlurBgSpec = Type.Any({
	description: "bool or {sigma=18,dim=0.86,scaleSharpX=1.0,scaleSharpY=1.0} (aspect-aware: fills bars on mismatched clips and stays 100% sharp no-op on aspect-matched clips)",
});
const GlslCompactSpec = Type.Object({
	fragment: Type.String({ description: "GLSL ES 1.00 or #version 300 es (uTexSampler,uTime,uResolution,vTexSamplingCoord)" }),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any())),
	startMs: Type.Optional(Type.Number()),
	endMs: Type.Optional(Type.Number()),
});

const ClipSpec = Type.Object(
	{
		source: Type.String(),
		isImage: Type.Optional(Type.Boolean()),
		freezeAtMs: Type.Optional(Type.Number({ description: "freeze video frame at ms for durationMs" })),
		startMs: Type.Optional(Type.Number({ description: "source in-point ms (alias: trimStartMs)" })),
		endMs: Type.Optional(Type.Number({ description: "source out-point ms (alias: trimEndMs)" })),
		trimStartMs: Type.Optional(Type.Number({ description: "alias of startMs" })),
		trimEndMs: Type.Optional(Type.Number({ description: "alias of endMs" })),
		durationMs: Type.Optional(Type.Number()),
		atMs: Type.Optional(Type.Number({ description: "absolute timeline start ms (auto-computes gap or overlap/trim)" })),
		frameRate: Type.Optional(Type.Number()),
		gapMs: Type.Optional(Type.Number()),
		fit: Type.Optional(StringEnum(["fill", "blur_pad", "letterbox", "fit_width"] as const, { description: "explicit per-clip aspect framing (blur_pad is no-op when aspect already matches)" })),
		transition: Type.Optional(
			Type.Any({
				description:
					"incoming transition from previous clip: name or {type,durationMs=500,easing|curve,feather=0.08,fadeColor?,durationFromMotion?,audioCrossfade=true,fragment?}: crossfade|fade_black|fade_white|fade_color|wipe_left|right|up|down|iris_in|out|push_left|right|up|down|slide_left|right|up|down|zoom_in|out|blur_dissolve|glsl",
			}),
		),
		transitionOut: Type.Optional(Type.Any({ description: "outgoing transition to next clip (same types/schema as transition)" })),
		fade: Type.Optional(Type.Any({ description: "{in?,out?,color?='#000000',curve?} zero-extra-FBO RGB dip fade to any hex color" })),
		ramp: Type.Optional(Type.Any({ description: "{brightness?,contrast?,saturation?,exposure?,alpha?,blur?} each {from,to,startMs?,endMs?|over?,curve?}" })),
		shaderPreset: Type.Optional(Type.Any({ description: "built-in GPU preset: 'grain'|'light_leak'|'vignette'|'bokeh'|'film_halation'|'bloom'|'chromatic_aberration'|'duotone' or {preset,blendMode?,opacity?,params?}" })),
		speed: Type.Optional(Type.Number()),
		speedSegments: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "[{startMs|fromMs,endMs|toMs,speed}] (0.1..16; clip-relative or auto-shifted source-relative)" })),
		maintainPitch: Type.Optional(Type.Boolean()),
		removeAudio: Type.Optional(Type.Boolean()),
		removeVideo: Type.Optional(Type.Boolean()),
		rotation: Type.Optional(Type.Number({ description: "deg (def 0)" })),
		scale: Type.Optional(Type.Number({ description: "multiplier (def 1)" })),
		alpha: Type.Optional(Type.Number({ description: "0..1 (def 1)" })),
		crop: Type.Optional(Type.Array(Type.Number(), { description: "[left,right,bottom,top] NDC -1..1" })),
		contrast: Type.Optional(Type.Number({ description: "-1..1 (def 0)" })),
		brightness: Type.Optional(Type.Number({ description: "-1..1 (def 0)" })),
		blur: Type.Optional(Type.Number({ description: "sigma 0..50 (def 0)" })),
		blurBackground: Type.Optional(BlurBgSpec),
		motion: Type.Optional(
			Type.Any({
				description: "{fromScale,toScale,fromX,toX,fromY,toY,fromRotation,toRotation,durationMs?,easing?,keyframes?}",
			}),
		),
		rgb: Type.Optional(Type.Record(Type.String(), Type.Number(), { description: "{r,g,b} 0..4 (def 1)" })),
		hue: Type.Optional(Type.Number({ description: "deg (def 0)" })),
		saturation: Type.Optional(Type.Number({ description: "video HSL saturation -100..100 or -1..1 (def 0); for clip audio warmth use audioSaturation" })),
		lightness: Type.Optional(Type.Number({ description: "video HSL lightness -100..100 or -1..1 (def 0)" })),
		grayscale: Type.Optional(Type.Boolean()),
		invert: Type.Optional(Type.Boolean()),
		lut: Type.Optional(Type.String({ description: ".cube or HaldCLUT PNG" })),
		colorGrade: Type.Optional(Type.Any({ description: "same as colorGrade" })),
		chromaKey: Type.Optional(Type.Any({ description: "same as chromaKey" })),
		lumaKey: Type.Optional(Type.Any({ description: "same as lumaKey" })),
		mask: Type.Optional(Type.Any({ description: "same as mask" })),
		gain: Type.Optional(Type.Number({ description: "0..4 linear (def 1; alias: ambienceGain)" })),
		ambienceGain: Type.Optional(Type.Number({ description: "clip ambient audio level 0..4 (alias of gain)" })),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		fadeCurve: Type.Optional(FadeCurveMode),
		gainKeyframes: Type.Optional(GainKeyframesArray),
		soundscape: Type.Optional(SoundscapePreset),
		audioSaturation: Type.Optional(Type.Any({ description: "clip audio tape/tube warmth: bool or {drive,mix}" })),
		glsl: Type.Optional(Type.Any({ description: "same as glsl" })),
	},
	{
		additionalProperties: true,
		description: "Clip item (also accepts flattenForSlowMotion and all audio.* mastering/pitch/channel fields; use audioSaturation for clip audio saturation)",
	},
);

const LayoutSpec = Type.Object(
	{
		x: Type.Optional(Type.Number({ description: "NDC -1..1" })),
		y: Type.Optional(Type.Number({ description: "NDC -1..1 (+y up)" })),
		overlayAnchorX: Type.Optional(Type.Number()),
		overlayAnchorY: Type.Optional(Type.Number()),
		scale: Type.Optional(Type.Number({ description: "0.05..4 (def 1)" })),
		alpha: Type.Optional(Type.Number({ description: "0..1 (def 1)" })),
		rotation: Type.Optional(Type.Number({ description: "deg" })),
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		keyframes: Type.Optional(KeyframesArray),
	},
	{ additionalProperties: true, description: "Primary lane PiP/split-screen layout (also scaleX, scaleY)" },
);

const VideoTrackSpec = Type.Object(
	{
		source: Type.Optional(Type.String()),
		isImage: Type.Optional(Type.Boolean()),
		clips: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "clip list (same shape as clips[])" })),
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
		alpha: Type.Optional(Type.Number({ description: "0..1 (def 1)" })),
		rotation: Type.Optional(Type.Number({ description: "deg" })),
		keyframes: Type.Optional(KeyframesArray),
	},
	{
		additionalProperties: true,
		description: "PiP/split-screen video track (also accepts lut, colorGrade, chromaKey, lumaKey, mask, scaleX/Y, fadeInMs/OutMs)",
	},
);

const AudioTrackSpec = Type.Object(
	{
		source: Type.String(),
		startMs: Type.Optional(Type.Number({ description: "source audio clip start offset ms" })),
		endMs: Type.Optional(Type.Number({ description: "source audio clip end offset ms" })),
		timelineStartMs: Type.Optional(Type.Number({ description: "timeline insertion position ms (alias: gapMs, insertAtMs; def 0)" })),
		timelineEndMs: Type.Optional(Type.Number({ description: "timeline stop position ms (clips audio cleanly at this timeline timestamp)" })),
		gapMs: Type.Optional(Type.Number({ description: "alias of timelineStartMs (leading silence on timeline ms)" })),
		trimToVideo: Type.Optional(Type.Boolean({ description: "auto-trim audio track to primary video duration so BGM never extends output length (def true)" })),
		loop: Type.Optional(Type.Boolean()),
		gain: Type.Optional(Type.Number({ description: "0..4 linear (def 1)" })),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		fadeCurve: Type.Optional(FadeCurveMode),
		gainKeyframes: Type.Optional(GainKeyframesArray),
		autoDuck: Type.Optional(
			Type.Any({
				description: "2-pass ducking vs Track 0 speech: true or {mode:'dynamic_eq'|'gain',duckDb,attackMs,releaseMs,centerFreqHz=1200,q=0.72}",
			}),
		),
		soundscape: Type.Optional(SoundscapePreset),
	},
	{
		additionalProperties: true,
		description: "Extra audio track (also accepts all audio.* mastering, pitch, sampleRate, channels, channelBalance, skipSilence)",
	},
);

const OverlaySpec = Type.Object(
	{
		type: StringEnum(["text", "styled_text", "image", "lottie", "progress_bar", "timecode", "subtitles"] as const),
		text: Type.Optional(Type.String({ description: "text or inline SRT/VTT (supports <00:01.200> word tags)" })),
		runs: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "multi-span rich text: [{text,sizePx?,color?,background?,bold?,italic?,letterSpacing?,fontPath?}]" })),
		vertical: Type.Optional(Type.Boolean({ description: "traditional right-to-left vertical CJK typography" })),
		source: Type.Optional(Type.String({ description: "image / .json|.lottie / .srt|.vtt path" })),
		fontPath: Type.Optional(Type.String({ description: ".ttf/.otf/.ttc font path (workspace or /system/fonts/...; supports CJK TTC collections)" })),
		fontTtcIndex: Type.Optional(Type.Number({ description: "optional TTC collection index (auto-picks SC face for Noto*CJK*.ttc)" })),
		cues: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "[{startMs,endMs,text,words?:[{startMs,endMs,text}]}]" })),
		karaoke: Type.Optional(Type.Boolean({ description: "word-by-word highlight (auto-timed if words omitted)" })),
		highlightColor: Type.Optional(Type.String({ description: "#RRGGBB (def #FFD43B)" })),
		highlightBgColor: Type.Optional(Type.String({ description: "#AARRGGBB pill bg" })),
		animation: Type.Optional(StringEnum(["none", "pop", "slide_up", "fade", "karaoke_fill"] as const)),
		attachToClip: Type.Optional(Type.Number({ description: "clip index to follow automatically when clip lengths/transitions change" })),
		offsetMs: Type.Optional(Type.Number({ description: "with attachToClip: offset ms from clip anchor (def 0)" })),
		durationMs: Type.Optional(Type.Number({ description: "with attachToClip/startMs: overlay display duration ms" })),
		anchorTo: Type.Optional(StringEnum(["start", "end"] as const, { description: "with attachToClip: anchor offsetMs to clip start or end (def start)" })),
		anchor: Type.Optional(StringEnum(["top-left", "top-center", "top-right", "center-left", "center", "center-right", "bottom-left", "bottom-center", "bottom-right"] as const, { description: "pixel-ergonomic screen anchor (overrides NDC x/y; pairs with insetPx & safeArea)" })),
		insetPx: Type.Optional(Type.Any({ description: "pixel margin from anchored edge: number or {x,y}" })),
		safeArea: Type.Optional(Type.Any({ description: "clamp inside safe area: true|'title'|'action'|'reels'|'shorts'|{leftPx,rightPx,topPx,bottomPx}" })),
		x: Type.Optional(Type.Number({ description: "NDC -1..1" })),
		y: Type.Optional(Type.Number({ description: "NDC -1..1 (+y up; subtitles def -0.78)" })),
		overlayAnchorX: Type.Optional(Type.Number()),
		overlayAnchorY: Type.Optional(Type.Number()),
		scale: Type.Optional(Type.Number({ description: "0.05..4 (def 1)" })),
		alpha: Type.Optional(Type.Number({ description: "0..1 (def 1)" })),
		rotation: Type.Optional(Type.Number({ description: "deg" })),
		color: Type.Optional(Type.String()),
		strokeColor: Type.Optional(Type.String()),
		strokeWidth: Type.Optional(Type.Number()),
		background: Type.Optional(Type.String({ description: "pill/box fill color (#AARRGGBB, #RRGGBB, rgba(...))" })),
		backgroundAlpha: Type.Optional(Type.Number({ description: "optional 0..1 opacity override for background" })),
		cornerRadius: Type.Optional(Type.Number({ description: "pill corner radius px" })),
		paddingPx: Type.Optional(Type.Number({ description: "pill padding px (horizontal = 1.5x)" })),
		maxWidthPx: Type.Optional(Type.Number()),
		letterSpacing: Type.Optional(Type.Number({ description: "em tracking (def 0)" })),
		lineSpacingMult: Type.Optional(Type.Number({ description: "line height multiplier 0.6..3.0" })),
		autoShrink: Type.Optional(Type.Boolean({ description: "subtitles: auto-shrink font to fit maxLines (def true)" })),
		maxLines: Type.Optional(Type.Number({ description: "subtitles: max lines before auto-shrink 1..6 (def 2)" })),
		bold: Type.Optional(Type.Boolean()),
		italic: Type.Optional(Type.Boolean()),
		shadow: Type.Optional(Type.Boolean()),
		align: Type.Optional(StringEnum(["left", "center", "right"] as const)),
		sizePx: Type.Optional(Type.Number()),
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
		keyframes: Type.Optional(KeyframesArray),
	},
	{
		additionalProperties: true,
		description: "Overlay (also scaleX/Y, speed[lottie], hdrLuminanceMultiplier, widthPx/heightPx/totalDurationMs[progress_bar], showCentis/prefix[timecode])",
	},
);

const VideoComposeParams = Type.Object(
	{
		clips: Type.Optional(Type.Array(ClipSpec, { description: "clip list (optional when project is supplied; also accepts '@clips.json' string reference)" })),
		project: Type.Optional(Type.String({ description: "load/create project JSON or unified .pi-doc.json manifest (stores assets, composition, renderHistory)" })),
		patch: Type.Optional(Type.Any({ description: "RFC 7396 Merge Patch object (supports clipsPatch/overlaysPatch/audioTracksPatch/videoTracksPatch) OR RFC 6902 JSON Patch array" })),
		saveProject: Type.Optional(Type.Any({ description: "persist resolved composition JSON to path / .pi-doc.json (or true to save back to project)" })),
		dumpProject: Type.Optional(Type.String({ description: "dump resolved composition JSON to path (add dumpOnly=true to skip rendering)" })),
		dumpOnly: Type.Optional(Type.Boolean({ description: "with dumpProject: write JSON and return without rendering" })),
		dryRun: Type.Optional(Type.Boolean({ description: "validate all clips/fonts/effects and return exact computed timeline ({index,timelineStartMs,timelineEndMs,srcInMs,srcOutMs,overlapMs}, transitions, dimensions, bitrate) without encoding" })),
		validate: Type.Optional(Type.Boolean({ description: "preflight validate all clips/tracks/overlays/fonts/container in one pass without throwing (returns valid, issues[], clipProbes[], timeline)" })),
		snapshot: Type.Optional(Type.Any({ description: "instant single-frame PNG preview at ms (number or {timeMs,maxWidth?,outputPath?}) without full encode" })),
		sampleFrames: Type.Optional(Type.Array(Type.Number(), { description: "post-render timestamps ms to extract PNG preview frames in the same call" })),
		verifyFrames: Type.Optional(Type.Any({ description: "post-render QA frame verification: true or {timestampsMs?,crop?:'center'|'bottom'|'top'|{x,y,w,h},strip?:true,luma?:true,maxWidth?} (Rec.709 exposure/contrast/clipping metrics)" })),
		inlineImage: Type.Optional(Type.Boolean({ description: "attach snapshot / sampleFrames / verifyFrames strip PNG directly as ImageContent" })),
		prepareAssets: Type.Optional(Type.Any({ description: "content-addressed asset normalization cache (rotation bake/CFR/H.264 SDR): true or {targetFps?,maxLongSide?,forceSdr?}" })),
		beatSync: Type.Optional(Type.Any({ description: "snap clip cuts to audio beats/bars/onsets: true or {source?,cutOn?:'beat'|'bar'|'half_bar'|'onset',beatsPerBar?,offsetMs?,maxShiftMs?,mode?:'trim'|'speed'}" })),
		safeArea: Type.Optional(Type.Any({ description: "global overlay safe-area clamp: true|'title'|'action'|'reels'|'shorts'|{leftPx,rightPx,topPx,bottomPx}" })),
		safeAreaGuide: Type.Optional(Type.Boolean({ description: "draw translucent dashed safe-area guide frame (for draft checks)" })),
		ambienceDuck: Type.Optional(Type.Any({ description: "duck primary clip ambience when narration audioTrack speaks: true or {onTrack?,duckDb?,thresholdDb?}" })),
		primaryLayout: Type.Optional(LayoutSpec),
		videoTracks: Type.Optional(Type.Array(VideoTrackSpec, { description: "overlay/PiP tracks rendered ON TOP of primary (later tracks above earlier ones; auto aspect-fit & gap-hidden)" })),
		audioTracks: Type.Optional(Type.Array(AudioTrackSpec)),
		audio: Type.Optional(
			Type.Object(
				{
					gain: Type.Optional(Type.Number({ description: "0..4 linear (def 1)" })),
					fadeInMs: Type.Optional(Type.Number()),
					fadeOutMs: Type.Optional(Type.Number()),
					fadeCurve: Type.Optional(FadeCurveMode),
					gainKeyframes: Type.Optional(GainKeyframesArray),
					normalizeLufs: Type.Optional(Type.Number({ description: "2-pass BS.1770-5 LUFS (-14 YT, -16 Pod, -23 EBU)" })),
					truePeakLimitDb: Type.Optional(Type.Number({ description: "dBTP ceiling (def -1.0; also works standalone without normalizeLufs)" })),
					soundscape: Type.Optional(SoundscapePreset),
					eq: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "[{type:highpass|lowpass|bandpass|notch|peak|lowshelf|highshelf|allpass,freqHz,gainDb?,q?}]" })),
					compressor: Type.Optional(Type.Any({ description: "bool or {thresholdDb=-18,ratio=3.5,attackMs=10,releaseMs=120,kneeDb=6,makeupGainDb=0}" })),
					limiter: Type.Optional(Type.Any({ description: "bool or {ceilingDb=-1,lookaheadMs=5,releaseMs=80}" })),
					denoise: Type.Optional(Type.Any({ description: "bool or {strength=0.72,noiseSampleStartMs?,noiseSampleEndMs?}" })),
					reverb: Type.Optional(Type.Any({ description: "bool or {roomSize=0.55,damping=0.45,wet=0.25,dry=0.88,width=1}" })),
					channels: Type.Optional(AudioChannelsMode),
					channelBalance: Type.Optional(Type.Number({ description: "-1..1" })),
					pitch: Type.Optional(Type.Number({ description: "0.25..4" })),
					sampleRate: Type.Optional(Type.Number({ description: "8000..192000 Hz" })),
					skipSilence: Type.Optional(Type.Boolean()),
				},
				{
					additionalProperties: true,
					description:
						"Master audio (also accepts noiseGate, deesser, multibandCompressor, saturation/audioSaturation, delay [bool or params obj], plus numeric stereoWidth [0..2], midGainDb [-24..24], sideGainDb [-24..24])",
				},
			),
		),
		overlays: Type.Optional(Type.Array(OverlaySpec)),
		blurBackground: Type.Optional(BlurBgSpec),
		lut: Type.Optional(Type.String({ description: ".cube or HaldCLUT PNG" })),
		colorGrade: Type.Optional(
			Type.Any({
				description:
					"{temperature,tint,exposure,highlights,shadows,vibrance,lift,gamma,gain,acesFilmic,vignette,sharpen,grain,chromaticAberration,halation}",
			}),
		),
		chromaKey: Type.Optional(Type.Any({ description: "bool or {color='#00FF00',similarity=0.34,smoothness=0.12,spill=0.55}" })),
		lumaKey: Type.Optional(Type.Any({ description: "bool or {threshold=0.08,smoothness=0.16,invert=false}" })),
		mask: Type.Optional(
			Type.Any({
				description: "{shape:'rounded_rect'|'circle'|'ellipse'|'linear_gradient'|'radial_gradient',cornerRadius=0.08,feather=0.015,inset=0,angleDeg=0,invert=false}",
			}),
		),
		glsl: Type.Optional(GlslCompactSpec),
		output: Type.Optional(
			Type.Object(
				{
					path: Type.Optional(Type.String()),
					dryRun: Type.Optional(Type.Boolean({ description: "same as top-level dryRun" })),
					quality: Type.Optional(Type.Any({ description: "semantic ladder: 'draft'(540p/24fps fast)|'low'|'medium'|'high'|'master' or 1..5" })),
					targetSizeMb: Type.Optional(Type.Number({ description: "auto-solve video bitrate to match target file size in MiB" })),
					exportAudio: Type.Optional(Type.Any({ description: "also export mastered companion audio alongside video: true, path string, or {path?,container?:'m4a'|'wav'|'ogg'}" })),
					container: Type.Optional(StringEnum(["mp4", "fmp4", "m4a", "aac", "ogg", "webm", "wav"] as const, { description: "m4a/aac/ogg/wav auto audio-only export" })),
					width: Type.Optional(Type.Number({ description: "output width px (when width < height, portraitEncoding auto-enables)" })),
					height: Type.Optional(Type.Number({ description: "output height px" })),
					layout: Type.Optional(StringEnum(["scale_to_fit", "scale_to_fit_with_crop", "stretch"] as const)),
					resampling: Type.Optional(StringEnum(["default", "lanczos"] as const)),
					frameRate: Type.Optional(Type.Number()),
					bitrate: Type.Optional(Type.Number({ description: "bps 200000..100000000 (auto resolution-aware default, e.g. ~10.6 Mbps for 1080p30)" })),
					bitrateMode: Type.Optional(StringEnum(["vbr", "cbr"] as const)),
					iFrameIntervalSec: Type.Optional(Type.Number()),
					maxBFrames: Type.Optional(Type.Number()),
					audioBitrate: Type.Optional(Type.Number({ description: "bps 32000..512000 (e.g. 192000)" })),
					codecDbLite: Type.Optional(Type.Boolean({ description: "def false (avoid encoder bitrate override)" })),
					videoMime: Type.Optional(StringEnum(["auto", "h264", "h265", "hevc", "av1", "vp9", "vp8"] as const, { description: "h264 auto-applies OpenGL HDR->SDR tone-mapping when inputs are HDR" })),
					audioMime: Type.Optional(StringEnum(["aac", "opus", "vorbis"] as const)),
					hdrMode: Type.Optional(StringEnum(["keep", "tone_map_sdr", "tone_map_mediacodec", "force_sdr"] as const)),
					retainUltraHdr: Type.Optional(Type.Boolean()),
					transmuxVideo: Type.Optional(Type.Boolean({ description: "lossless copy (concat/audio-swap; no video fx/resize/transitions)" })),
					transmuxAudio: Type.Optional(Type.Boolean({ description: "lossless copy (single audio track; no audio fx/mix/transitions)" })),
					mp4EditListTrim: Type.Optional(Type.Boolean({ description: "single-clip pure trim only" })),
					portraitEncoding: Type.Optional(Type.Boolean({ description: "auto-true whenever width < height; set false only to force landscape + rotation metadata" })),
					resumeFromPath: Type.Optional(Type.String({ description: "mp4 only: Transformer.resume() (cannot be combined with speed/speedSegments)" })),
					previewOnly: Type.Optional(Type.Boolean({ description: "save instant .pi-comp.json draft for CompositionPlayer" })),
					saveToGallery: Type.Optional(Type.Boolean()),
					album: Type.Optional(Type.String()),
				},
				{ additionalProperties: true },
			),
		),
	},
	{
		additionalProperties: true,
		description:
			"Returns computed timeline ({index,timelineStartMs,timelineEndMs,srcInMs,srcOutMs,overlapMs}, totalDurationMs) and actual output codec/bitrate/LUFS. Top-level fields accept '@file.json' references; project+patch avoids resending full JSON. Use overlay anchor+insetPx+safeArea or NDC x/y in [-1..1]. Easings: linear|ease|ease_in|ease_out|ease_in_out|ease_in_cubic|ease_out_cubic|ease_in_out_cubic|spring|bounce|cubic_bezier(x1,y1,x2,y2).",
	},
);

const ShizukuParams = Type.Object({
	action: Type.Optional(StringEnum(["exec", "packages", "prop", "status"] as const)),
	command: Type.Optional(Type.String({ description: "exec: shell command to run as ADB (uid=2000) or root" })),
	cwd: Type.Optional(Type.String({ description: "exec: optional working directory" })),
	stdin: Type.Optional(Type.String({ description: "exec: optional UTF-8 text fed to stdin" })),
	env: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "exec: extra environment variables" })),
	timeoutMs: Type.Optional(Type.Number({ description: "exec: timeout in ms (default 30000; >30000 runs async with streaming progress)" })),
	maxOutputBytes: Type.Optional(Type.Number({ description: "exec: max bytes per stream over OS pipe (default 524288, up to 4194304)" })),
	async: Type.Optional(Type.Boolean({ description: "exec: force background job polling" })),
	filter: Type.Optional(Type.String({ description: "packages: package name substring filter" })),
	includeSystem: Type.Optional(Type.Boolean({ description: "packages: include system apps (default false)" })),
	limit: Type.Optional(Type.Number({ description: "packages: max returned packages (default 100)" })),
	key: Type.Optional(Type.String({ description: "prop: Android system property key (e.g. ro.build.version.release)" })),
});

const CookieEntrySpec = Type.Object({ url: Type.String(), cookie: Type.String() });

const RenderAudioMuxSpec = Type.Any({
	description:
		"optional audio file path string or {source, startMs?, endMs?, loop?, gain?, fadeInMs?, fadeOutMs?, fadeCurve?, soundscape?, eq?, compressor?, limiter?, ...} muxed into MP4 without re-encoding video",
});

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
	sessionId: Type.Optional(Type.String({ description: "optional after open (defaults to the most recently active session)" })),
	url: Type.Optional(Type.String({ description: "open: http(s):// URL, data: URI, file:// URL, or local HTML file path" })),
	html: Type.Optional(Type.String({ description: "open: inline HTML content to load directly without a server" })),
	htmlPath: Type.Optional(Type.String({ description: "open: local HTML file path (served cleanly with sibling assets via WebViewAssetLoader)" })),
	script: Type.Optional(Type.String({ description: "eval: JS expression/statements (Promises are awaited automatically)" })),
	selector: Type.Optional(Type.String({ description: "extract/click/type/scroll: CSS selector" })),
	text: Type.Optional(Type.String({ description: "type: text to enter" })),
	submit: Type.Optional(Type.Boolean({ description: "type: press Enter / submit form after typing" })),
	x: Type.Optional(Type.Number({ description: "click/scroll: X coordinate" })),
	y: Type.Optional(Type.Number({ description: "click/scroll: Y coordinate" })),
	deltaX: Type.Optional(Type.Number({ description: "scroll: relative horizontal delta" })),
	deltaY: Type.Optional(Type.Number({ description: "scroll: relative vertical delta" })),
	position: Type.Optional(StringEnum(["top", "bottom"] as const)),
	waitForSelector: Type.Optional(Type.String()),
	waitMs: Type.Optional(Type.Number()),
	timeoutMs: Type.Optional(Type.Number()),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	hardware: Type.Optional(Type.Boolean({ description: "default true (Activity-hosted VirtualDisplay GPU / WebGL)" })),
	isolatedProfile: Type.Optional(Type.Boolean({ description: "open: isolate cookies/storage in dedicated WebView ProfileStore profile" })),
	blockMedia: Type.Optional(Type.Boolean({ description: "open: block images/fonts/video/audio for fast scraping" })),
	blockUrls: Type.Optional(Type.Array(Type.String(), { description: "open: URL substrings to block with HTTP 204" })),
	darkMode: Type.Optional(Type.Boolean({ description: "enable WebSettingsCompat algorithmic darkening" })),
	initScript: Type.Optional(Type.String({ description: "open: JS injected before page scripts via official WebViewCompat.addDocumentStartJavaScript" })),
	fullPage: Type.Optional(Type.Boolean({ description: "screenshot: capture stitched full-page scroll" })),
	maxHeight: Type.Optional(Type.Number({ description: "screenshot: fullPage height cap (default 8192, max 12288)" })),
	headers: Type.Optional(Type.Record(Type.String(), Type.String())),
	userAgent: Type.Optional(Type.String({ description: "defaults to Desktop Chrome UA; pass 'mobile' for stock Android UA or any custom UA string" })),
	includeHtml: Type.Optional(Type.Boolean()),
	maxLinks: Type.Optional(Type.Number()),
	filter: Type.Optional(Type.String({ description: "network: URL substring filter" })),
	clear: Type.Optional(Type.Boolean({ description: "network/cookies/type: clear before/after" })),
	limit: Type.Optional(Type.Number()),
	set: Type.Optional(Type.Array(CookieEntrySpec)),
	cookies: Type.Optional(
		Type.Object({
			set: Type.Optional(Type.Array(CookieEntrySpec)),
			clear: Type.Optional(Type.Boolean()),
		}),
	),
	format: Type.Optional(StringEnum(["png", "jpg", "webp"] as const)),
	quality: Type.Optional(Type.Number({ description: "1..100 for jpg/webp" })),
	pageSize: Type.Optional(StringEnum(["a4", "letter", "legal", "a3", "a5"] as const)),
	pageWidthPt: Type.Optional(Type.Number({ description: "pdf: custom page width in PostScript pt (144..2400)" })),
	pageHeightPt: Type.Optional(Type.Number({ description: "pdf: custom page height in PostScript pt (144..3400)" })),
	landscape: Type.Optional(Type.Boolean()),
	marginMm: Type.Optional(Type.Number()),
	maxPages: Type.Optional(Type.Number()),
	inlineImage: Type.Optional(Type.Boolean({ description: "screenshot: attach captured image directly as ImageContent" })),
	outputPath: Type.Optional(Type.String()),
});

const WebRenderParams = Type.Object(
	{
		url: Type.Optional(Type.String()),
		html: Type.Optional(Type.String()),
		htmlPath: Type.Optional(Type.String()),
		template: Type.Optional(StringEnum(["title", "chapter", "lower_third", "quote", "credit"] as const, { description: "offline cinema HTML card template (zero external CDN)" })),
		templateParams: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "{title,subtitle?,eyebrow?,number?,author?,items?,theme?:'dark'|'light'|'warm_film'|'editorial'|'transparent',align?,accentColor?,backgroundColor?,textColor?}" })),
		mode: Type.Optional(StringEnum(["video", "image", "extract", "pdf"] as const)),
		width: Type.Optional(Type.Number({ description: "output width px (with dpr=1.0 default, CSS viewport width = width px)" })),
		height: Type.Optional(Type.Number({ description: "output height px (with dpr=1.0 default, CSS viewport height = height px)" })),
		dpr: Type.Optional(Type.Any({ description: "devicePixelRatio 0.5..4.0 or 'device' (def 1.0: 1 CSS px = 1 output px, fontScale=1.0)" })),
		items: Type.Optional(
			Type.Array(Type.Record(Type.String(), Type.Any()), {
				description: "batch render up to 64 HTML/template cards reusing one warm WebView: [{html|htmlPath|url|template, templateParams?, outputPath, width?, height?, dpr?, evalJs?, waitMs?, format?, quality?}]",
			}),
		),
		batch: Type.Optional(
			Type.Array(Type.Record(Type.String(), Type.Any()), {
				description: "alias of items[]",
			}),
		),
		frames: Type.Optional(
			Type.Array(Type.Record(Type.String(), Type.Any()), {
				description: "capture multiple frames from one loaded page via window.__renderAt(timeMs) or evalJs: [{timeMs?, evalJs?, waitMs?, outputPath, format?, quality?}]",
			}),
		),
		sampleFrames: Type.Optional(Type.Array(Type.Number(), { description: "video: extract PNG preview frames at ms timestamps after render" })),
		fps: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number({ description: "video: ms" })),
		timeMs: Type.Optional(Type.Number({ description: "image: timestamp in ms" })),
		waitMs: Type.Optional(Type.Number()),
		waitForSelector: Type.Optional(Type.String()),
		evalJs: Type.Optional(Type.String({ description: "JS expression/statements (Promises are awaited)" })),
		includeHtml: Type.Optional(Type.Boolean()),
		userAgent: Type.Optional(Type.String()),
		headers: Type.Optional(Type.Record(Type.String(), Type.String())),
		cookies: Type.Optional(
			Type.Object({
				set: Type.Optional(Type.Array(CookieEntrySpec)),
				clear: Type.Optional(Type.Boolean()),
				get: Type.Optional(Type.Any({ description: "bool or URL string" })),
			}),
		),
		hardware: Type.Optional(Type.Boolean({ description: "default true (Activity-hosted VirtualDisplay GPU / WebGL)" })),
		requireHardware: Type.Optional(Type.Boolean({ description: "fail fast instead of falling back to software WebView when Activity is backgrounded (use for WebGL/Three.js)" })),
		initScript: Type.Optional(Type.String({ description: "JS injected before page scripts via official WebViewCompat.addDocumentStartJavaScript" })),
		codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
		bitrate: Type.Optional(Type.Number({ description: "bps 500000..80000000 (def 10000000)" })),
		bitrateMode: Type.Optional(StringEnum(["vbr", "cbr", "cq"] as const)),
		iFrameIntervalSec: Type.Optional(Type.Number()),
		audio: Type.Optional(RenderAudioMuxSpec),
		format: Type.Optional(StringEnum(["mp4", "png", "jpg", "webp", "pdf"] as const)),
		quality: Type.Optional(Type.Number({ description: "1..100 for jpg/webp" })),
		pageSize: Type.Optional(StringEnum(["a4", "letter", "legal", "a3", "a5"] as const)),
		pageWidthPt: Type.Optional(Type.Number({ description: "pdf: custom page width in PostScript pt (144..2400)" })),
		pageHeightPt: Type.Optional(Type.Number({ description: "pdf: custom page height in PostScript pt (144..3400)" })),
		landscape: Type.Optional(Type.Boolean()),
		marginMm: Type.Optional(Type.Number()),
		maxPages: Type.Optional(Type.Number()),
		inlineImage: Type.Optional(Type.Boolean({ description: "image/video/extract/items/frames: attach rendered image or sampled video frame(s) directly as ImageContent" })),
		outputPath: Type.Optional(Type.String()),
		saveToGallery: Type.Optional(Type.Boolean()),
		album: Type.Optional(Type.String()),
	},
	{ additionalProperties: true },
);

const ShaderPassSpec = Type.Object({
	agsl: Type.Optional(Type.String({ description: "post-process AGSL shader reading previous pass via inputShaderName (default uPrev)" })),
	inputShaderName: Type.Optional(Type.String({ description: "uniform shader name for previous pass (default uPrev)" })),
	blurRadius: Type.Optional(Type.Number({ description: "optional RenderEffect Gaussian blur radius" })),
	inputImage: Type.Optional(Type.String()),
	inputImages: Type.Optional(Type.Record(Type.String(), Type.String())),
	inputBuffers: Type.Optional(Type.Record(Type.String(), Type.String())),
	uniforms: Type.Optional(Type.Record(Type.String(), Type.Any())),
});

const ShaderTextOverlaySpec = Type.Object(
	{
		text: Type.String({ description: "UTF-8/CJK text (supports \\n multiline)" }),
		x: Type.Optional(Type.Number({ description: "normalized 0..1 (def 0.5) or pixel >1" })),
		y: Type.Optional(Type.Number({ description: "normalized 0..1 (def 0.5) or pixel >1" })),
		sizePx: Type.Optional(Type.Number({ description: "font size px (def 56)" })),
		color: Type.Optional(Type.String({ description: "#RRGGBB / #AARRGGBB / rgba(...)" })),
		fontPath: Type.Optional(Type.String({ description: ".ttf/.otf/.ttc path (workspace or /system/fonts/...)" })),
		fontTtcIndex: Type.Optional(Type.Number({ description: "optional TTC collection index" })),
		bold: Type.Optional(Type.Boolean()),
		italic: Type.Optional(Type.Boolean()),
		align: Type.Optional(StringEnum(["left", "center", "right"] as const)),
		letterSpacing: Type.Optional(Type.Number()),
		lineSpacingMult: Type.Optional(Type.Number()),
		maxWidthPx: Type.Optional(Type.Number()),
		strokeColor: Type.Optional(Type.String()),
		strokeWidth: Type.Optional(Type.Number()),
		shadow: Type.Optional(Type.Boolean()),
		background: Type.Optional(Type.String({ description: "pill background color" })),
		backgroundAlpha: Type.Optional(Type.Number({ description: "0..1 background opacity" })),
		cornerRadius: Type.Optional(Type.Number()),
		paddingPx: Type.Optional(Type.Number()),
		alpha: Type.Optional(Type.Number({ description: "0..1 (def 1)" })),
		startMs: Type.Optional(Type.Number({ description: "video: appear time ms" })),
		endMs: Type.Optional(Type.Number({ description: "video: hide time ms" })),
		fadeInMs: Type.Optional(Type.Number()),
		fadeOutMs: Type.Optional(Type.Number()),
	},
	{ additionalProperties: true, description: "GPU Canvas text overlay drawn directly over shader output" },
);

const ShaderRenderParams = Type.Object(
	{
		preset: Type.Optional(Type.Any({ description: "built-in cinema GPU preset: 'grain'|'light_leak'|'vignette'|'bokeh'|'film_halation'|'bloom'|'chromatic_aberration'|'duotone' or {preset,blendMode?,opacity?,params?}" })),
		presetParams: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "tuning for preset: {intensity?,speed?,size?,threshold?,colorA?,colorB?}" })),
		blendMode: Type.Optional(StringEnum(["normal", "screen", "multiply", "overlay", "add", "soft_light", "lighten", "darken"] as const, { description: "composite shader/preset over inputImage or inputVideo" })),
		opacity: Type.Optional(Type.Number({ description: "0..1 blend opacity over inputImage/inputVideo (def 1)" })),
		inputVideo: Type.Optional(Type.String({ description: "apply preset/glsl (API 28+ zero-copy Media3) or agsl (API 33+) directly to a video while preserving audio" })),
		glsl: Type.Optional(Type.String({ description: "with inputVideo: GLSL ES fragment shader running zero-copy via Media3 Transformer (API 28+)" })),
		muteAudio: Type.Optional(Type.Boolean({ description: "with inputVideo: strip original video audio (def false)" })),
		agsl: Type.Optional(Type.String({ description: "AGSL source (Android 13+); auto-binds uResolution, uTime, uInput/uInputSize, inputImages, inputBuffers (optional when preset/glsl/inputImage/overlays is used)" })),
		passes: Type.Optional(Type.Array(ShaderPassSpec, { description: "optional multi-pass RenderEffect post-processing chain" })),
		overlays: Type.Optional(Type.Array(ShaderTextOverlaySpec, { description: "optional GPU Canvas text/title-card overlays (supports custom CJK/serif fontPath, pill bg, stroke, shadow, video startMs/endMs/fade)" })),
		blurRadius: Type.Optional(Type.Number({ description: "optional RenderEffect blur radius on base pass" })),
		previewTimesMs: Type.Optional(Type.Array(Type.Number(), { description: "image: batch render multiple timestamps from one compiled shader; video: extract sample PNGs" })),
		sampleFrames: Type.Optional(Type.Array(Type.Number(), { description: "alias of previewTimesMs" })),
		mode: Type.Optional(StringEnum(["image", "video"] as const)),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		fps: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number({ description: "video: ms (defaults to inputVideo duration when inputVideo is set)" })),
		timeSec: Type.Optional(Type.Number({ description: "start timestamp in sec (image: frame time; video: uTime offset)" })),
		codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
		bitrate: Type.Optional(Type.Number({ description: "bps 500000..80000000 (auto resolution-aware default)" })),
		bitrateMode: Type.Optional(StringEnum(["vbr", "cbr", "cq"] as const)),
		iFrameIntervalSec: Type.Optional(Type.Number()),
		audio: Type.Optional(RenderAudioMuxSpec),
		format: Type.Optional(StringEnum(["png", "jpg", "webp", "mp4"] as const)),
		quality: Type.Optional(Type.Number({ description: "1..100 for jpg/webp" })),
		opaque: Type.Optional(Type.Boolean({ description: "image: set false for transparent PNG/WebP (default false for png/webp)" })),
		tileMode: Type.Optional(StringEnum(["clamp", "repeat", "mirror", "decal"] as const)),
		fitMode: Type.Optional(StringEnum(["raw", "stretch", "cover", "contain"] as const)),
		inputImage: Type.Optional(Type.String({ description: "single input image; auto-binds to uInput (or sole declared uniform shader) + uInputSize" })),
		inputImages: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "named shader image inputs {uniformName: path}" })),
		inputBuffers: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "named raw/unpremultiplied shader buffers via setInputBuffer" })),
		uniforms: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "float, float[], int, bool, or #RRGGBB/#AARRGGBB color uniforms (declare color uniform with layout(color) uniform half4)" })),
		inlineImage: Type.Optional(Type.Boolean({ description: "image/preview/video: attach rendered image or sampled frame(s) directly as ImageContent" })),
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
		description: "Browse device gallery and albums (sortable), inspect media tracks/HDR/EXIF/XMP (single or 4-way parallel sources[] + optional .pi-doc.json caching), edit/strip EXIF (UTF-8/CJK XMP), extract frames (single, sources[], or items[{source,timestampsMs}] with failOnMissing), build timeline strips (uniform/beatAligned/luma), contact sheets, scene cuts, summary-default BS.1770-5 analyze_audio, import into workspace, or save to gallery (sync or async job).",
		promptSnippet: "Browse gallery, batch inspect media/EXIF, extract frames/timeline strip/contact sheet, detect scene cuts, analyze LUFS/BPM, import or save",
		promptGuidelines: [
			"Before editing, pass project='film.pi-doc.json' to inspect(sources=[...]) and analyze_audio (defaults to compact summary while caching full beats/onsets on disk), plus contact_sheet or strip(beatAligned=true, measureLuma=true) to preview footage cleanly.",
			"Pass inlineImage=true with action=\"frames\" (source/sources[]/items[]), \"strip\", \"contact_sheet\", or \"scene_cuts\" to view images directly.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("media_library"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaLibraryParams,
		outputSchema: GenericResultSchema,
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
			};
			const rawRes = await bridgeCall<Record<string, unknown>>(
				endpointMap[params.action],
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
		description: "Studio hardware video/audio editor via Media3 Transformer 1.11.1: project JSON / `.pi-doc.json` + RFC 7396/6902 patch + `@file.json` refs, dryRun/validate + enriched timeline readback (`atMs` & `attachToClip`), instant `snapshot` + post-render `sampleFrames`/`verifyFrames`, `quality` ladder (`draft` 540p) + `targetSizeMb`, `prepareAssets` normalization cache, `beatSync` cut snapping, 22 dual-lane transitions (`fade_color`, `durationFromMotion`), per-clip `fit`/`ramp`/`fade`/`shaderPreset`, pixel `anchor`+`insetPx`+`safeArea`+multi-span `runs[]`+vertical CJK+API 33+ ICU line-breaking, 2-pass BS.1770-5 LUFS + `ambienceDuck` + companion `exportAudio`, honest codec/bitrate/LUFS readback, and CompositionPlayer live drafts.",
		promptSnippet: "Edit, grade, beat-sync, patch projects, snapshot/verify frames, burn rich CJK/karaoke subtitles, master audio, and hardware-encode video/audio",
		promptGuidelines: [
			"Use project='film.pi-doc.json' (or project='film.json') + patch={...} for multi-round edits instead of resending huge JSON; iterate fast with output.quality='draft' (540p/24fps), dryRun=true / validate=true, snapshot=ms, and verifyFrames={strip:true,luma:true} + inlineImage=true.",
			"Use overlay attachToClip + offsetMs for clip-locked captions (auto-updates when clip lengths/transitions change) and anchor + insetPx + safeArea='reels'|'title' instead of hand-calculating NDC.",
			"Fast paths: prepareAssets=true caches normalized phone footage; transmuxVideo=true for lossless concat/audio-swap; previewOnly=true for instant .pi-comp.json draft.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		executionMode: "sequential",
		defaultActive: initial.has("video_engine"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: VideoComposeParams,
		outputSchema: GenericResultSchema,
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
			const label = clipCount > 0 ? `${clipCount} clip(s)` : args?.project ? String(args.project) : "project";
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
			const started = await bridgeCall<Record<string, unknown>>(
				"/app/video/compose",
				withRequestCwd(params as unknown as Record<string, unknown>, ctx),
				signal,
				params.snapshot !== undefined ? 60_000 : 30_000,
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
		outputSchema: GenericResultSchema,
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
			outputSchema: GenericResultSchema,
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
				let res = await bridgeCall<Record<string, unknown>>(
					endpointMap[params.action],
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
			description: "Render HTML/SVG/Canvas/WebGL, offline cinema templates (`title`/`chapter`/`lower_third`/`quote`/`credit`), or URLs offscreen to frame-accurate MP4 video (with optional zero-reencode audio & `sampleFrames`), PNG/JPG/WebP image (single, `items[]`/`batch[]` reusing a warm WebView, or `frames[]`, with `dpr=1.0` default or `'device'`), DOM extract, or vector PDF.",
			promptSnippet: "Render HTML/templates/Canvas/WebGL or URLs to MP4 (with audio & sampleFrames), batch title cards, DOM extract, or PDF",
			promptGuidelines: [
				"Use template='title'|'chapter'|'lower_third'|'quote'|'credit' (single or inside batch[]/items[]) for instant offline title cards without writing raw HTML. Default dpr=1.0 (or 'device' for native DPI). Pass sampleFrames=[ms...] + inlineImage=true even on video renders to inspect frames immediately.",
				"Use web_render only for HTML/CSS/SVG/Canvas/WebGL rendering (never to edit existing videos; prefer shader_render for GPU effects/presets). For MP4 animation, define window.__renderAt(timeMs) and set requireHardware=true for WebGL/Three.js.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
			executionMode: "sequential",
			annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
			parameters: WebRenderParams,
			outputSchema: GenericResultSchema,
			prepareArguments(raw) {
				if (!raw || typeof raw !== "object") return raw as Static<typeof WebRenderParams>;
				const obj = normalizePathFields(raw as Record<string, unknown>, ["htmlPath", "outputPath", "url"]);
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
			description: "Render GPU cinema presets (`grain`/`light_leak`/`vignette`/`bokeh`/`film_halation`/`bloom`/`chromatic_aberration`/`duotone`), custom AGSL (Android 13+) or zero-copy Media3 GLSL/preset passes directly onto `inputVideo` (API 28+, preserving audio) or `inputImage` with official Skia `blendMode` + `opacity`, multi-timestamp `previewTimesMs` batch preview, multi-pass RenderEffect, GPU Canvas text `overlays[]`, and hardware MP4 encoding.",
			promptSnippet: "Render GPU presets, AGSL/GLSL effects onto images or inputVideo with blendMode/opacity, previewTimesMs, and GPU title overlays",
			promptGuidelines: [
				"Use built-in preset='light_leak'|'bokeh'|'film_halation'|'grain'|'bloom'|'vignette'|'chromatic_aberration'|'duotone' + blendMode + opacity (works directly on inputVideo via zero-copy Media3 on API 28+, or standalone/inputImage via AGSL on API 33+).",
				"Use previewTimesMs=[0,1000,2000] + inlineImage=true to preview animated shaders across multiple timestamps in one compiled GPU pass before full video export.",
			],
			namespace: MEDIA_NAMESPACE,
			exposure,
			executionMode: "sequential",
			annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
			parameters: ShaderRenderParams,
			outputSchema: GenericResultSchema,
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

	let deferredVisible = initial.has("gpu_renderer");
	registerDeferredTools(deferredVisible ? "deferred" : "hidden");

	// Interactive slash command for inspecting/managing the native Android bridge directly.
	pi.registerCommand("android-bridge", {
		description: "Inspect Android native bridge status, active media/GPU jobs, or close headless browsers",
		getArgumentCompletions(prefix) {
			const subs = [
				{ value: "status", label: "status", description: "Show Android bridge capabilities & Shizuku status" },
				{ value: "jobs", label: "jobs", description: "List recent/active background render & Shizuku jobs" },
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
		syncActiveTools(live ?? new Set<string>());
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
