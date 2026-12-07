/**
 * Built-in Pi 1.7.0 extension (`builtin:pi-android-bridge`).
 *
 * 6 focused native Android tools across 4 opt-in capability groups:
 *  - `media_library`    [direct]   MediaStore list (sortable)/albums, Media3 Inspector/EXIF/XMP UTF-8/UltraHDR inspect, EXIF strip/write (full CJK/UTF-8 XMP on JPEG/PNG/WebP), Media3 FrameExtractor keyframes (single & sources[] batch)/thumbnail/contact_sheet/scene_cuts, ITU-R BS.1770-5 analyze_audio (LUFS/TruePeak/BPM/music-aware VAD/summary/waveform), import/save
 *  - `video_compose`    [direct]   Media3 Transformer 1.11.1 studio timeline (21 dual-lane transitions, dryRun + timeline dump, 3-way Cinema color grade + ACES + LUT, smart aspect-aware blurBackground, Chroma/Luma key, SDF masks, freeze frame, CSS cubic-bezier/spring/bounce keyframes, custom-font pill/karaoke subtitles, 2-pass LUFS + pro audio mastering chain + Dynamic EQ ducking, auto portraitEncoding & H.264 SDR tone-map, mp4/fmp4/m4a/aac/ogg/webm/wav, resume, real-time CompositionPlayer drafts)
 *  - `android_shizuku`  [direct]   Full Android shell via official Shizuku UserService (streaming pipes, stdin/env, process-group cleanup, packages/prop queries)
 *  - `web_browser`      [deferred] Persistent hardware WebView sessions (1 CSS px = 1 px viewport, open, eval/Promise, click, type, scroll, extract, screenshot, pdf, network/blockMedia, ProfileStore isolation, cookies, close)
 *  - `web_render`       [deferred] Deterministic HTML/SVG/Canvas/WebGL or URL -> MP4 (with optional zero-reencode audio muxing)/PNG/JPG/WebP/PDF via warm-pooled WebView (dpr=1.0 default: 1 CSS px = 1 output px, items[] batch & frames[] multi-frame) + WebViewAssetLoader + EGL MediaCodec
 *  - `shader_render`    [deferred] Android 13+ AGSL RuntimeShader + multi-pass RenderEffect + GPU Canvas text overlays[] (custom CJK fonts/pills/stroke) + EGL MediaCodec (with optional audio muxing, auto-bound inputImage/uInput/uInputSize, fitMode, DECAL, blurRadius, opaque)
 *
 * Follows official Pi 1.7.0 Extension API:
 *  - `prepareArguments` parameter normalization
 *  - `outputSchema` + `structuredContent` for Pi `codemode`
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
	Union: (anyOf: JsonSchemaNode[], opts?: Record<string, unknown>): JsonSchemaNode => ({
		...(opts ?? {}),
		anyOf,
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
			"analyze_audio",
			"contact_sheet",
			"scene_cuts",
			"import",
			"save",
		] as const),
		source: Type.Optional(Type.String({ description: "path or content:// URI" })),
		sources: Type.Optional(Type.Array(Type.String(), { description: "frames/contact_sheet: batch multiple videos/images (contact_sheet: 1..64 numbered grid)" })),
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
		intervalMs: Type.Optional(Type.Number({ description: "frames: sample step ms" })),
		thumbnail: Type.Optional(Type.Boolean({ description: "frames: smart thumbnail" })),
		exact: Type.Optional(Type.Boolean({ description: "exact frame seek (frames/contact_sheet/scene_cuts)" })),
		async: Type.Optional(Type.Boolean({ description: "frames: async job" })),
		maxWidth: Type.Optional(Type.Number()),
		format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const)),
		quality: Type.Optional(Type.Number({ description: "1..100" })),
		inlineImage: Type.Optional(Type.Boolean({ description: "attach output image(s) as ImageContent" })),
		columns: Type.Optional(Type.Number({ description: "contact_sheet/scene_cuts: 1..8 (def 4)" })),
		rows: Type.Optional(Type.Number({ description: "contact_sheet: 1..8 (def 4)" })),
		tileWidth: Type.Optional(Type.Number({ description: "contact_sheet/scene_cuts: px (def 320, batch def 240)" })),
		showTimestamps: Type.Optional(Type.Boolean({ description: "contact_sheet/scene_cuts: draw compact corner timestamp/index label (def true; false for clean deliverable grid)" })),
		framesPerSource: Type.Optional(Type.Number({ description: "contact_sheet(sources): frames per video 1..4 (def 1)" })),
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		computeBeats: Type.Optional(Type.Boolean({ description: "analyze_audio: BPM/beats (def true)" })),
		summary: Type.Optional(Type.Boolean({ description: "analyze_audio: compact output omitting raw beatsMs/onsetsMs/waveform arrays while keeping beatCount/onsetCount/BPM/LUFS/speechRanges (def false)" })),
		maxBeats: Type.Optional(Type.Number({ description: "analyze_audio: cap returned beatsMs length" })),
		maxOnsets: Type.Optional(Type.Number({ description: "analyze_audio: cap returned onsetsMs length" })),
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
			"Extra tuning: fileName/name (save), showLabels/timestamps (contact_sheet), includeBeats/includeOnsets/includeWaveform/silenceThresholdDb(-38)/minSilenceMs(350)/paddingMs(60)/waveformBuckets(96) (analyze_audio).",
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
	description: "bool or {sigma=18,dim=0.86,scaleSharpX=1.0,scaleSharpY=1.0} (aspect-aware: fills letterbox/pillarbox bars on mismatched clips and stays 100% sharp no-op on aspect-matched clips; set on global or individual clips)",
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
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		frameRate: Type.Optional(Type.Number()),
		gapMs: Type.Optional(Type.Number()),
		transition: Type.Optional(
			Type.Any({
				description:
					"incoming transition from previous clip: name or {type,durationMs=500,easing,feather=0.08,audioCrossfade=true,fragment?}: crossfade|fade_black|fade_white|wipe_left|right|up|down|iris_in|out|push_left|right|up|down|slide_left|right|up|down|zoom_in|out|blur_dissolve|glsl",
			}),
		),
		transitionOut: Type.Optional(Type.Any({ description: "outgoing transition to next clip (same types/schema as transition)" })),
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
		gain: Type.Optional(Type.Number({ description: "0..4 linear (def 1)" })),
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
		source: Type.Optional(Type.String({ description: "image / .json|.lottie / .srt|.vtt path" })),
		fontPath: Type.Optional(Type.String({ description: ".ttf/.otf/.ttc font path (workspace or /system/fonts/...; supports CJK TTC collections)" })),
		fontTtcIndex: Type.Optional(Type.Number({ description: "optional TTC collection index (auto-picks SC face for Noto*CJK*.ttc)" })),
		cues: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "[{startMs,endMs,text,words?:[{startMs,endMs,text}]}]" })),
		karaoke: Type.Optional(Type.Boolean({ description: "word-by-word highlight (auto-timed if words omitted)" })),
		highlightColor: Type.Optional(Type.String({ description: "#RRGGBB (def #FFD43B)" })),
		highlightBgColor: Type.Optional(Type.String({ description: "#AARRGGBB pill bg" })),
		animation: Type.Optional(StringEnum(["none", "pop", "slide_up", "fade", "karaoke_fill"] as const)),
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
		clips: Type.Array(ClipSpec),
		dryRun: Type.Optional(Type.Boolean({ description: "validate all clips/fonts/effects and return exact computed timeline (per-clip startMs/endMs, transitions, output dimensions, bitrate, effectiveVideoMime) without encoding" })),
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
			Type.Object({
				path: Type.Optional(Type.String()),
				dryRun: Type.Optional(Type.Boolean({ description: "same as top-level dryRun" })),
				container: Type.Optional(StringEnum(["mp4", "fmp4", "m4a", "aac", "ogg", "webm", "wav"] as const, { description: "m4a/aac/ogg/wav auto audio-only export" })),
				width: Type.Optional(Type.Number({ description: "output width px (when width < height, portraitEncoding auto-enables)" })),
				height: Type.Optional(Type.Number({ description: "output height px" })),
				layout: Type.Optional(StringEnum(["scale_to_fit", "scale_to_fit_with_crop", "stretch"] as const)),
				resampling: Type.Optional(StringEnum(["default", "lanczos"] as const)),
				frameRate: Type.Optional(Type.Number()),
				bitrate: Type.Optional(Type.Number({ description: "bps 200000..100000000 (auto resolution-aware default, e.g. ~12 Mbps for 1080p30)" })),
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
			}),
		),
	},
	{
		description:
			"Returns computed timeline (per-clip startMs/endMs, transitions, totalDurationMs) on both dryRun and full encode. NDC anchors x/y in [-1..1] (0=center; pair overlayAnchorX/Y=±1 at edges). Easings: linear|ease|ease_in|ease_out|ease_in_out|ease_in_cubic|ease_out_cubic|ease_in_out_cubic|spring|bounce|cubic_bezier(x1,y1,x2,y2).",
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

const WebRenderParams = Type.Object({
	url: Type.Optional(Type.String()),
	html: Type.Optional(Type.String()),
	htmlPath: Type.Optional(Type.String()),
	mode: Type.Optional(StringEnum(["video", "image", "extract", "pdf"] as const)),
	width: Type.Optional(Type.Number({ description: "output width px (with dpr=1.0 default, CSS viewport width = width px)" })),
	height: Type.Optional(Type.Number({ description: "output height px (with dpr=1.0 default, CSS viewport height = height px)" })),
	dpr: Type.Optional(Type.Number({ description: "devicePixelRatio 0.5..4.0 (def 1.0: 1 CSS px = 1 output px, fontScale=1.0; set 2.0 for 2x HiDPI)" })),
	items: Type.Optional(
		Type.Array(Type.Record(Type.String(), Type.Any()), {
			description: "batch render up to 64 HTML cards/images reusing one warm WebView: [{html|htmlPath|url, outputPath, width?, height?, dpr?, evalJs?, waitMs?, format?, quality?}]",
		}),
	),
	frames: Type.Optional(
		Type.Array(Type.Record(Type.String(), Type.Any()), {
			description: "capture multiple frames from one loaded page via window.__renderAt(timeMs) or evalJs: [{timeMs?, evalJs?, waitMs?, outputPath, format?, quality?}]",
		}),
	),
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
			get: Type.Optional(Type.Union([Type.Boolean(), Type.String()])),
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
	inlineImage: Type.Optional(Type.Boolean({ description: "image/extract/items/frames: attach rendered image(s) directly as ImageContent" })),
	outputPath: Type.Optional(Type.String()),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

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

const ShaderRenderParams = Type.Object({
	agsl: Type.Optional(Type.String({ description: "AGSL source (Android 13+); auto-binds uResolution, uTime, uInput/uInputSize, inputImages, inputBuffers (optional if inputImage+blurRadius or overlays[] is used)" })),
	passes: Type.Optional(Type.Array(ShaderPassSpec, { description: "optional multi-pass RenderEffect post-processing chain" })),
	overlays: Type.Optional(Type.Array(ShaderTextOverlaySpec, { description: "optional GPU Canvas text/title-card overlays (supports custom CJK/serif fontPath, pill bg, stroke, shadow, video startMs/endMs/fade)" })),
	blurRadius: Type.Optional(Type.Number({ description: "optional RenderEffect blur radius on base pass" })),
	mode: Type.Optional(StringEnum(["image", "video"] as const)),
	width: Type.Optional(Type.Number()),
	height: Type.Optional(Type.Number()),
	fps: Type.Optional(Type.Number()),
	durationMs: Type.Optional(Type.Number({ description: "video: ms" })),
	timeSec: Type.Optional(Type.Number({ description: "start timestamp in sec (image: frame time; video: uTime offset)" })),
	codec: Type.Optional(StringEnum(["h264", "hevc"] as const)),
	bitrate: Type.Optional(Type.Number({ description: "bps 500000..80000000 (def 10000000)" })),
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
	inlineImage: Type.Optional(Type.Boolean({ description: "image: attach rendered image directly as ImageContent" })),
	outputPath: Type.Optional(Type.String()),
	saveToGallery: Type.Optional(Type.Boolean()),
	album: Type.Optional(Type.String()),
});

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
		description: "Browse device gallery and albums (sortable), inspect media tracks/HDR/EXIF/XMP, edit or strip EXIF (full UTF-8/CJK via XMP on JPEG/PNG/WebP), extract video frames (single or sources[] batch)/thumbnails/contact sheets, detect scene cuts (HSV Bhattacharyya with sparse-GOP auto-exact fallback), analyze audio (ITU-R BS.1770-5 LUFS/TruePeak/BPM/music-aware VAD/summary/waveform), import into workspace, or save to gallery.",
		promptSnippet: "Browse gallery, inspect media/EXIF, extract frames/contact sheets, detect scene cuts, analyze LUFS/BPM/silence, import or save",
		promptGuidelines: [
			"Before editing, start with contact_sheet (single source or sources[] batch grid; saves ~90% vision tokens; pass showTimestamps=false for clean deliverables) + scene_cuts + analyze_audio (pass summary=true to avoid dumping hundreds of raw beat/onset timestamps into context).",
			"Pass inlineImage=true with action=\"frames\" (supports source or sources[]), \"contact_sheet\", or \"scene_cuts\" to view images directly.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("media_library"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaLibraryParams,
		outputSchema: GenericResultSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof MediaLibraryParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["source", "uri", "path", "destPath", "outputPath", "outputDir"]);
			if (Array.isArray(obj.sources)) {
				obj.sources = obj.sources.map((s) => stripAtPrefix(s));
			}
			if (obj.action === "list_albums") obj.action = "albums";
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
			const target = (Array.isArray(args?.sources) && args.sources.length > 0 ? `${args.sources.length} items` : null) ?? args?.source ?? args?.path ?? args?.uri ?? args?.query ?? args?.album ?? args?.type ?? "";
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
			} else if (Array.isArray(d.tiles) && d.path) {
				summary = theme.fg("success", `${d.columns ?? "?"}x${d.rows ?? "?"} sheet (${d.width ?? "?"}x${d.height ?? "?"}) → ${d.path}`);
			} else if (Array.isArray(d.frames)) {
				summary = theme.fg("success", `Extracted ${d.frames.length} frame(s)` + (d.extractor ? ` (${d.extractor})` : ""));
			} else if (Array.isArray(d.items)) {
				summary = theme.fg("muted", `${d.items.length} media item(s)` + (d.partialAccess ? " [partial access]" : ""));
			} else if (Array.isArray(d.albums)) {
				summary = theme.fg("muted", `${d.albums.length} album(s)`);
			} else if (d.path) {
				summary = theme.fg("success", `${d.path} ${formatBytesShort(d.bytes)}`.trim());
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
			if (params.action === "frames" && typeof rawRes.jobId === "string" && typeof rawRes.status === "string") {
				try {
					const done = await waitForJob(rawRes.jobId, {
						signal,
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `Frames: ${st.progress}% (${st.stage})`);
							onUpdate?.({
								content: [{ type: "text", text: `FrameExtractor (${st.stage}): ${st.progress}%` }],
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
				} else if ((params.action === "contact_sheet" || params.action === "scene_cuts") && typeof payload.path === "string") {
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

	pi.registerTool({
		name: "video_compose",
		label: "Video Compose",
		description: "Studio hardware video/audio editor via Media3 Transformer 1.11.1: 21 dual-lane transitions (incl. slide_up/down), dryRun + per-clip timeline timecodes, 3-way Cinema color grade + ACES + 3D LUT, smart aspect-aware blurBackground, Chroma/Luma key, SDF shape masks, freeze frame, CSS cubic-bezier/spring/bounce keyframes, custom-font pill & Karaoke subtitles, 2-pass ITU-R BS.1770-5 LUFS normalization + pro audio mastering + Dynamic EQ auto-ducking, auto portraitEncoding & H.264 SDR tone-map, mp4/fmp4/m4a/aac/ogg/webm/wav export, resume, and instant CompositionPlayer live drafts.",
		promptSnippet: "Edit, grade, transition, master audio, burn custom-font/karaoke subtitles, dry-run timeline, and hardware-encode video/audio",
		promptGuidelines: [
			"Use video_compose (100+ fps hardware) for all video/audio editing, concat, subtitles, grading, keying, mastering, audio swap, and audio-only export (m4a/aac/ogg/wav)—never re-render existing video via web_render or CPU ffmpeg.",
			"Call dryRun=true first on multi-clip timelines to validate clips/fonts/effects and get exact per-clip timeline.clips[].startMs/endMs for subtitle alignment without encoding.",
			"Fast paths: transmuxVideo=true for lossless concat or audio swap (no video fx/resize/transitions); add transmuxAudio=true only for untouched single-track audio; mp4EditListTrim=true for single-clip trim; previewOnly=true for instant .pi-comp.json draft.",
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
			const obj = normalizePathFields(raw as Record<string, unknown>, ["lut"]);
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
				obj.overlays = obj.overlays.map((ov) =>
					ov && typeof ov === "object" ? normalizePathFields(ov as Record<string, unknown>, ["source", "fontPath"]) : ov,
				);
			}
			if (Array.isArray(obj.audioTracks)) {
				obj.audioTracks = obj.audioTracks.map((t) =>
					t && typeof t === "object" ? normalizePathFields(t as Record<string, unknown>, ["source"]) : t,
				);
			}
			if (obj.output && typeof obj.output === "object") {
				const outObj = normalizePathFields(obj.output as Record<string, unknown>, ["path", "resumeFromPath"]);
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
			const modeTag = args?.dryRun || args?.output?.dryRun ? " [dry-run]" : args?.output?.previewOnly ? " [draft]" : "";
			const out = args?.output?.path ? ` → ${args.output.path}` : "";
			return textComponent([`${theme.bold("video_compose")} ${theme.fg("accent", `${clipCount} clip(s)${modeTag}`)}${theme.fg("muted", out)}`]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", typeof d.stage === "string" ? `${d.stage} ${d.progress ?? 0}%` : "done");
			if (d.dryRun === true) {
				const dim = d.width && d.height ? `${d.width}x${d.height} ` : "";
				const dur = typeof d.durationMs === "number" && d.durationMs > 0 ? `${(d.durationMs / 1000).toFixed(1)}s ` : "";
				const mime = typeof d.effectiveVideoMime === "string" ? `${d.effectiveVideoMime} ` : "";
				summary = theme.fg("success", `Dry-run OK ${dim}${dur}${mime}`.trim());
			} else if (d.path) {
				const prefix = d.previewOnly ? "Live draft " : "";
				const dim = d.width && d.height ? `${d.width}x${d.height} ` : "";
				const dur = typeof d.durationMs === "number" && d.durationMs > 0 ? `${(d.durationMs / 1000).toFixed(1)}s ` : "";
				summary = theme.fg("success", `${prefix}${dim}${dur}${formatBytesShort(d.bytes)} → ${d.path}`.trim());
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof VideoComposeParams>, signal, onUpdate, ctx) {
			const started = await bridgeCall<Record<string, unknown>>(
				"/app/video/compose",
				withRequestCwd(params as unknown as Record<string, unknown>, ctx),
				signal,
				30_000,
			);
			if (started.dryRun === true || started.previewOnly === true || typeof started.jobId !== "string") {
				return buildResultWithImages(started, []);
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
				const payload = done.output ?? (done as unknown as Record<string, unknown>);
				return buildResultWithImages(payload, []);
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
			description: "Render HTML/SVG/Canvas/WebGL/local <video> or URLs offscreen to frame-accurate MP4 video (via window.__renderAt(timeMs), with optional zero-reencode audio muxing), PNG/JPG/WebP image (single, items[] batch, or frames[] multi-frame reusing a warm WebView with dpr=1.0 default so 1 CSS px = 1 output px), DOM extract, or vector PDF.",
			promptSnippet: "Render HTML/Canvas/WebGL/local <video> or URLs to MP4 (with optional audio), image/batch cards, DOM extract, or PDF",
			promptGuidelines: [
				"Default dpr=1.0 (1 CSS px = 1 output px, fontScale=1.0, clipped Presentation) so px-based CSS matches width×height 1:1 with zero device-DPI shrink or dark-card edge seams. Reuse one warm WebView via items[] for multiple title cards or frames[] for multi-frame capture. Pass inlineImage=true to inspect renders.",
				"Use web_render only for HTML/CSS/SVG/Canvas/WebGL rendering (never to edit existing videos; prefer shader_render for pure GPU effects or GPU text cards). For MP4 animation, define window.__renderAt(timeMs) (no rAF loop; return false on hold frames); set requireHardware=true for WebGL/Three.js.",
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
				if (Array.isArray(obj.items)) {
					obj.items = obj.items.map((it) =>
						it && typeof it === "object"
							? normalizePathFields(it as Record<string, unknown>, ["htmlPath", "outputPath", "url"])
							: it,
					);
				}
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
				const mode = Array.isArray(args?.items) && args.items.length > 0
					? `batch(${args.items.length})`
					: Array.isArray(args?.frames) && args.frames.length > 0
						? `frames(${args.frames.length})`
						: typeof args?.mode === "string"
							? args.mode
							: args?.format === "png" || args?.format === "jpg" || args?.format === "jpeg" || args?.format === "webp"
								? "image"
								: args?.format === "pdf"
									? "pdf"
									: args?.url
										? "extract"
										: "video";
				const src = String(args?.url ?? args?.htmlPath ?? (Array.isArray(args?.items) ? `${args.items.length} cards` : "(inline html)"));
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
			label: "AGSL Shader Render",
			description: "Render GPU images (PNG/JPG/WebP) or MP4 video (with optional zero-reencode audio muxing) from single- or multi-pass AGSL shaders (Android 13+) with uniform inputs, auto-bound inputImage/uInput/uInputSize, GPU Canvas text overlays[] (custom CJK fonts/pills/stroke), and RenderEffect blur.",
			promptSnippet: "Render GPU images, title cards (overlays[]), or MP4 video using AGSL shaders (Android 13+)",
			promptGuidelines: [
				"Prefer shader_render over web_render for pure GPU math/lighting/particle effects or fast GPU title cards with overlays[] (zero browser overhead). Write standard AGSL half4 main(float2 fragCoord) with auto-bound uResolution, uTime (sec), and uInput/uInputSize; declare color uniforms with layout(color) uniform half4; pass inlineImage=true to view image renders.",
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
				const obj = normalizePathFields(raw as Record<string, unknown>, ["inputImage", "outputPath"]);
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
				const mode = typeof args?.mode === "string" ? args.mode : args?.format === "mp4" ? "video" : "image";
				const dim = `${args?.width ?? 1080}x${args?.height ?? 1920}`;
				return textComponent([`${theme.bold("shader_render")} ${theme.fg("accent", mode)} ${theme.fg("muted", dim)}`]);
			},
			renderResult(result, opts, theme) {
				const d = (result.details ?? {}) as Record<string, unknown>;
				let summary = theme.fg("muted", typeof d.stage === "string" ? `${d.stage} ${d.progress ?? 0}%` : "done");
				if (d.path) summary = theme.fg("success", `${d.width ?? ""}x${d.height ?? ""} ${formatBytesShort(d.bytes)} → ${d.path}`.trim());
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
							ctx?.ui?.setStatus("android_media", `AGSL ${st.stage}: ${st.progress}%`);
							onUpdate?.({
								content: [{ type: "text", text: `AGSL render (${st.stage}): ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					let payload = done.output ?? (done as unknown as Record<string, unknown>);
					const images: InlineImageContent[] = [];
					if (params.inlineImage) {
						const loaded = await collectInlineImages([typeof payload.path === "string" ? payload.path : undefined], 1);
						images.push(...loaded.images);
						payload = withInlineSkipWarnings(payload, loaded.skipReasons);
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
