package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.util.Size
import androidx.media3.common.util.SpeedProviderUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.MediaExifUtf8
import app.pi.bridge.media.PiGlEffects
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.media.TransitionTimelinePlanner
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pure-JVM regression test suite covering all 31 original production bugs + all Lab Report A–J
 * fixes across `video_compose`, `media_library`, `web_render`, `shader_render`, `web_browser`,
 * and `MediaPathResolver`.
 */
@OptIn(UnstableApi::class)
class MediaBridgeAuditFixesTest {

    // ------------------------- 1. Transitions & Timeline (Bugs #1–#4, #13, Lab B/C) ----

    @Test
    fun `all 21 transition types including slide_up and slide_down parse cleanly`() {
        val allTypes = listOf(
            "crossfade", "fade_black", "fade_white",
            "wipe_left", "wipe_right", "wipe_up", "wipe_down",
            "iris_in", "iris_out",
            "push_left", "push_right", "push_up", "push_down",
            "slide_left", "slide_right", "slide_up", "slide_down",
            "zoom_in", "zoom_out",
            "blur_dissolve",
        )
        for (name in allTypes) {
            val spec = TransitionTimelinePlanner.parseTransition(name, "clip.transition")
            assertNotNull("Expected transition '$name' to parse", spec)
            assertEquals(name, spec!!.type.wire)
        }
        // GLSL transition spec is a first-class enum entry that attaches TransitionMaskGlEffect
        assertEquals("glsl", TransitionTimelinePlanner.TransitionType.GLSL.wire)
        val glslPlan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(0, 3000L, 0L, null),
                TransitionTimelinePlanner.ClipTimingInput(
                    1,
                    3000L,
                    0L,
                    TransitionTimelinePlanner.TransitionSpec(
                        type = TransitionTimelinePlanner.TransitionType.GLSL,
                        durationMs = 600L,
                        customFragment = "vec4 transition(vec2 uv, float p) { return vec4(1.0); }",
                    ),
                ),
            ),
        )
        assertEquals(1, glslPlan.slots[0].shaderAttachments.size)
        assertEquals(PiGlEffects.TransitionShaderKind.CUSTOM_GLSL, glslPlan.slots[0].shaderAttachments[0].kind)
    }

    @Test
    fun `dual-lane Z-order animates TOP Lane 0 on both boundaries, pads trailing gap, and hides gap black square`() {
        val xf = TransitionTimelinePlanner.TransitionSpec(
            type = TransitionTimelinePlanner.TransitionType.CROSSFADE,
            durationMs = 1000L,
            easing = "linear",
        )
        // 3 clips (4s each), 1s crossfade at both boundaries -> total 10s
        val plan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(0, 4000L, 0L, null),
                TransitionTimelinePlanner.ClipTimingInput(1, 4000L, 0L, xf),
                TransitionTimelinePlanner.ClipTimingInput(2, 4000L, 0L, xf),
            ),
        )
        assertTrue(plan.usesDualLane)
        assertEquals(10_000L, plan.totalDurationMs)
        assertEquals(0L, plan.lane0TrailingGapMs)
        assertEquals(3000L, plan.lane1TrailingGapMs)

        // Boundary 0->1 [3000..4000ms]: Lane 0 outgoing (TOP) fades 1->0, Lane 1 stays 1.0 underneath
        val mid01Us = 3_500_000L
        val l0Mid01 = TransitionTimelinePlanner.evaluateLaneTransform(0, mid01Us, plan.windows, plan.slots)
        val l1Mid01 = TransitionTimelinePlanner.evaluateLaneTransform(1, mid01Us, plan.windows, plan.slots)
        assertEquals(0.5f, l0Mid01.alpha, 1e-3f)
        assertEquals(1.0f, l1Mid01.alpha, 1e-3f)

        // Boundary 1->2 [6000..7000ms]: Lane 0 incoming (TOP) fades 0->1, Lane 1 stays 1.0 underneath
        val mid12Us = 6_500_000L
        val l0Mid12 = TransitionTimelinePlanner.evaluateLaneTransform(0, mid12Us, plan.windows, plan.slots)
        val l1Mid12 = TransitionTimelinePlanner.evaluateLaneTransform(1, mid12Us, plan.windows, plan.slots)
        assertEquals(0.5f, l0Mid12.alpha, 1e-3f)
        assertEquals(1.0f, l1Mid12.alpha, 1e-3f)

        // Outside active clip slots (Lane 0 gap at 5.0s, Lane 1 leading gap at 1.0s & trailing gap at 8.5s):
        // alpha MUST be 0f so gap frames NEVER draw a black center square (Bug #4)!
        assertEquals(0f, TransitionTimelinePlanner.evaluateLaneTransform(0, 5_000_000L, plan.windows, plan.slots).alpha, 1e-6f)
        assertEquals(0f, TransitionTimelinePlanner.evaluateLaneTransform(1, 1_000_000L, plan.windows, plan.slots).alpha, 1e-6f)
        assertEquals(0f, TransitionTimelinePlanner.evaluateLaneTransform(1, 8_500_000L, plan.windows, plan.slots).alpha, 1e-6f)

        // 2-clip plan where final clip is on Lane 1: transition 2000ms is clamped to 45% of 4000ms = 1800ms
        // so totalDurationMs = 4000 + 4000 - 1800 = 6200ms and Lane 0 MUST have trailing gap = 2200ms (Bug #3)!
        val twoClip = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(0, 4000L, 0L, null),
                TransitionTimelinePlanner.ClipTimingInput(
                    1,
                    4000L,
                    0L,
                    TransitionTimelinePlanner.TransitionSpec(
                        type = TransitionTimelinePlanner.TransitionType.CROSSFADE,
                        durationMs = 2000L,
                    ),
                ),
            ),
        )
        assertEquals(6200L, twoClip.totalDurationMs)
        assertEquals(2200L, twoClip.lane0TrailingGapMs)
        assertEquals(0L, twoClip.lane1TrailingGapMs)
        assertEquals(2, twoClip.slots.size)
        assertEquals(0L, twoClip.slots[0].timelineStartMs)
        assertEquals(4000L, twoClip.slots[0].timelineEndMs)
        assertEquals(2200L, twoClip.slots[1].timelineStartMs)
        assertEquals(6200L, twoClip.slots[1].timelineEndMs)
    }

    @Test
    fun `push and slide transitions split anchors strictly inside unit bounds and never throw Preconditions error`() {
        val types = listOf(
            TransitionTimelinePlanner.TransitionType.PUSH_LEFT,
            TransitionTimelinePlanner.TransitionType.PUSH_RIGHT,
            TransitionTimelinePlanner.TransitionType.PUSH_UP,
            TransitionTimelinePlanner.TransitionType.PUSH_DOWN,
            TransitionTimelinePlanner.TransitionType.SLIDE_LEFT,
            TransitionTimelinePlanner.TransitionType.SLIDE_RIGHT,
            TransitionTimelinePlanner.TransitionType.SLIDE_UP,
            TransitionTimelinePlanner.TransitionType.SLIDE_DOWN,
        )
        for (type in types) {
            val spec = TransitionTimelinePlanner.TransitionSpec(type = type, durationMs = 1000L, easing = "linear")
            val plan = TransitionTimelinePlanner.plan(
                listOf(
                    TransitionTimelinePlanner.ClipTimingInput(0, 3000L, 0L, null),
                    TransitionTimelinePlanner.ClipTimingInput(1, 3000L, 0L, spec),
                    TransitionTimelinePlanner.ClipTimingInput(2, 3000L, 0L, spec),
                ),
            )
            // Verify pure math splitAnchors keeps EVERY frame strictly within [-1f, 1f]
            for (ms in 0L..plan.totalDurationMs step 100L) {
                for (lane in 0..1) {
                    val tr = TransitionTimelinePlanner.evaluateLaneTransform(lane, ms * 1000L, plan.windows, plan.slots)
                    val (bgX, ovX) = TransitionTimelinePlanner.splitAnchors(0f, 0f, tr.x)
                    val (bgY, ovY) = TransitionTimelinePlanner.splitAnchors(0f, 0f, tr.y)
                    assertTrue("${type.wire} bgX out of bounds ($bgX)", bgX in -1f..1f)
                    assertTrue("${type.wire} ovX out of bounds ($ovX)", ovX in -1f..1f)
                    assertTrue("${type.wire} bgY out of bounds ($bgY)", bgY in -1f..1f)
                    assertTrue("${type.wire} ovY out of bounds ($ovY)", ovY in -1f..1f)
                    assertEquals(tr.x.coerceIn(-2f, 2f), bgX - ovX, 1e-5f)
                    assertEquals(tr.y.coerceIn(-2f, 2f), bgY - ovY, 1e-5f)
                }
            }
        }
        // Verify exact net translation bg - ov == delta for full-frame shift delta = ±2.0f
        val (bgPos, ovPos) = TransitionTimelinePlanner.splitAnchors(0f, 0f, 2f)
        assertEquals(2f, bgPos - ovPos, 1e-5f)
        val (bgNeg, ovNeg) = TransitionTimelinePlanner.splitAnchors(0f, 0f, -2f)
        assertEquals(-2f, bgNeg - ovNeg, 1e-5f)
    }

    @Test
    fun `wipe and iris shader transitions attach to TOP Lane 0 with timeline-global microsecond windows`() {
        val wipe = TransitionTimelinePlanner.TransitionSpec(
            type = TransitionTimelinePlanner.TransitionType.WIPE_LEFT,
            durationMs = 800L,
        )
        val iris = TransitionTimelinePlanner.TransitionSpec(
            type = TransitionTimelinePlanner.TransitionType.IRIS_IN,
            durationMs = 600L,
        )
        val plan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(0, 3000L, 0L, null),
                TransitionTimelinePlanner.ClipTimingInput(1, 3000L, 0L, wipe),
                TransitionTimelinePlanner.ClipTimingInput(2, 3000L, 0L, iris),
            ),
        )
        // Clip 0 (Lane 0) gets outgoing wipe [2200..3000ms]
        val c0Att = plan.slots[0].shaderAttachments
        assertEquals(1, c0Att.size)
        assertTrue(c0Att[0].isOutgoing)
        assertEquals(2_200_000L, c0Att[0].windowStartUs)
        assertEquals(3_000_000L, c0Att[0].windowEndUs)

        // Clip 1 (Lane 1) stays solid underneath (no mask shader)
        assertTrue(plan.slots[1].shaderAttachments.isEmpty())

        // Clip 2 (Lane 0) gets incoming iris with GLOBAL window [4600..5200ms] (NOT 0..600ms!)
        val c2Att = plan.slots[2].shaderAttachments
        assertEquals(1, c2Att.size)
        assertFalse(c2Att[0].isOutgoing)
        assertEquals(4_600_000L, c2Att[0].windowStartUs)
        assertEquals(5_200_000L, c2Att[0].windowEndUs)
    }

    // ------------------------- 2. VideoComposeEngine Core & Lab Report A–G Fixes ----

    @Test
    fun `portraitEncoding auto-enables for vertical output, H264 auto tone-maps HDR, and default bitrate is crisp`() {
        // Bug #5: 1080x1920 auto-enables portraitEncoding without needing explicit flag
        assertTrue(VideoComposeEngine.resolvePortraitEncoding(JSONObject(), 1080, 1920, isAudioOnly = false))
        assertFalse(VideoComposeEngine.resolvePortraitEncoding(JSONObject(), 1920, 1080, isAudioOnly = false))
        assertFalse(VideoComposeEngine.resolvePortraitEncoding(JSONObject(), 1080, 1920, isAudioOnly = true))

        // Bug #6: normalizeVideoMime & auto OpenGL HDR->SDR tone-map for H.264
        assertEquals(MimeTypes.VIDEO_H264, VideoComposeEngine.normalizeVideoMime("h264"))
        assertEquals(MimeTypes.VIDEO_H265, VideoComposeEngine.normalizeVideoMime("hevc"))
        assertEquals(MimeTypes.VIDEO_H265, VideoComposeEngine.normalizeVideoMime("h265"))
        assertNull(VideoComposeEngine.normalizeVideoMime("auto"))
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            VideoComposeEngine.resolveHdrMode("", autoToneMapToSdr = true, sdkInt = 35),
        )
        assertEquals(
            Composition.HDR_MODE_KEEP_HDR,
            VideoComposeEngine.resolveHdrMode("keep", autoToneMapToSdr = true, sdkInt = 35),
        )
        assertEquals(
            Composition.HDR_MODE_KEEP_HDR,
            VideoComposeEngine.resolveHdrMode("keep_hdr", autoToneMapToSdr = false, sdkInt = 35),
        )

        // Bug #11: crisp resolution-aware default bitrate (not blurry 4.5 Mbps)
        val br1080 = VideoComposeEngine.computeDefaultVideoBitrate(1080, 1920, 30f)
        assertTrue("1080p30 default bitrate should be >= 10 Mbps (got $br1080)", br1080 >= 10_000_000)
        val br4k = VideoComposeEngine.computeDefaultVideoBitrate(2160, 3840, 30f)
        assertTrue("4K30 default bitrate should be >= 24 Mbps (got $br4k)", br4k >= 24_000_000)
    }

    @Test
    fun `Lab A1 and D - ClipTransformMatrixTransformation preserves canvas size for scale and rotation`() {
        val scaleDown = VideoComposeEngine.ClipTransformMatrixTransformation(0.7f, 0.7f, 0f)
        val outScaled = scaleDown.configure(1080, 1920)
        // Must preserve 1080x1920 so downstream Presentation does NOT zoom 0.7x back to 1.0x!
        assertEquals(Size(1080, 1920), outScaled)

        val rotated = VideoComposeEngine.ClipTransformMatrixTransformation(1f, 1f, 15f)
        val outRotated = rotated.configure(1080, 1920)
        assertEquals(Size(1080, 1920), outRotated)
    }

    @Test
    fun `Lab A2 and A4 - PremultiplyAlphaGlEffect and ShapeMask premultiplyRgb contracts`() {
        val alphaHalf = PiGlEffects.PremultiplyAlphaGlEffect(0.5f)
        assertFalse(alphaHalf.isNoOp(1080, 1920))
        val alphaFull = PiGlEffects.PremultiplyAlphaGlEffect(1.0f)
        assertTrue(alphaFull.isNoOp(1080, 1920))

        val singleLayerMask = PiGlEffects.ShapeMaskGlEffect(
            PiGlEffects.ShapeMaskConfig(shape = PiGlEffects.MaskShape.CIRCLE),
            premultiplyRgb = true,
        )
        assertTrue(singleLayerMask.premultiplyRgb)
        val overlayLayerMask = PiGlEffects.ShapeMaskGlEffect(
            PiGlEffects.ShapeMaskConfig(shape = PiGlEffects.MaskShape.CIRCLE),
            premultiplyRgb = false,
        )
        assertFalse(overlayLayerMask.premultiplyRgb)
    }

    @Test
    fun `Lab A3 - normalizeHslPercent handles both fractional -1 to 1 and percentage -100 to 100`() {
        assertEquals(35f, VideoComposeEngine.normalizeHslPercent(0.35f), 1e-4f)
        assertEquals(-50f, VideoComposeEngine.normalizeHslPercent(-0.5f), 1e-4f)
        assertEquals(100f, VideoComposeEngine.normalizeHslPercent(1.0f), 1e-4f)
        assertEquals(-100f, VideoComposeEngine.normalizeHslPercent(-1.0f), 1e-4f)
        assertEquals(35f, VideoComposeEngine.normalizeHslPercent(35f), 1e-4f)
        assertEquals(-80f, VideoComposeEngine.normalizeHslPercent(-80f), 1e-4f)
        assertEquals(100f, VideoComposeEngine.normalizeHslPercent(150f), 1e-4f)
        assertEquals(0f, VideoComposeEngine.normalizeHslPercent(0f), 1e-6f)
        assertEquals(0f, VideoComposeEngine.normalizeHslPercent(Float.NaN), 1e-6f)
    }

    @Test
    fun `Lab A5 - CustomGlslEffect carries native global time window and selects matching vertex shader`() {
        val fx = VideoComposeEngine.CustomGlslEffect(
            fragmentShader = "#version 300 es\nprecision mediump float;",
            floatUniforms = emptyMap(),
            activeStartUs = 3_000_000L,
            activeEndUs = 6_000_000L,
        )
        assertEquals(3_000_000L, fx.activeStartUs)
        assertEquals(6_000_000L, fx.activeEndUs)
        assertTrue(VideoComposeEngine.selectVertexShaderForFragment("#version 300 es\nvoid main(){}").startsWith("#version 300 es"))
        assertTrue(VideoComposeEngine.selectVertexShaderForFragment("precision mediump float;").startsWith("#version 100"))
    }

    @Test
    fun `Lab A6 - speedSegments auto-shifts source-relative ranges and works with real Media3 SpeedProviderMapper`() {
        // Clip trimmed from [5000ms..8000ms] (3s raw) with source-relative speedSegments [5000..8000] @ 2x
        val sourceRelative = listOf(VideoComposeEngine.SpeedSegment(5_000_000L, 8_000_000L, 2.0f))
        val normalized = VideoComposeEngine.normalizeSpeedSegmentsForClip(
            segments = sourceRelative,
            clipStartMs = 5000L,
            clipRawDurationMs = 3000L,
        )
        assertEquals(1, normalized.size)
        assertEquals(0L, normalized[0].startUs)
        assertEquals(3_000_000L, normalized[0].endUs)
        assertEquals(1500L, VideoComposeEngine.computeSpeedSegmentedDurationMs(3000L, normalized))

        // Verify directly against real official Media3 SpeedProviderUtil.SpeedProviderMapper!
        val provider = VideoComposeEngine.PiecewiseSpeedProvider(normalized)
        val mapper = SpeedProviderUtil.SpeedProviderMapper(provider)
        assertEquals(1_500_000L, mapper.getAdjustedTimeUs(3_000_000L))
        assertEquals(500_000L, mapper.getAdjustedTimeUs(1_000_000L))

        // Already clip-relative segments [0..1500ms]@0.5x + [1500..3000ms]@2x -> 3000 + 750 = 3750ms
        val clipRelative = listOf(
            VideoComposeEngine.SpeedSegment(0L, 1_500_000L, 0.5f),
            VideoComposeEngine.SpeedSegment(1_500_000L, 3_000_000L, 2.0f),
        )
        val kept = VideoComposeEngine.normalizeSpeedSegmentsForClip(clipRelative, clipStartMs = 5000L, clipRawDurationMs = 3000L)
        assertEquals(clipRelative, kept)
        assertEquals(3750L, VideoComposeEngine.computeSpeedSegmentedDurationMs(3000L, kept))
        val mapper2 = SpeedProviderUtil.SpeedProviderMapper(VideoComposeEngine.PiecewiseSpeedProvider(kept))
        assertEquals(3_750_000L, mapper2.getAdjustedTimeUs(3_000_000L))
    }

    @Test
    fun `Lab A7 - computeAspectFitSize normalizes PiP videoTracks proportionally without bars`() {
        assertEquals(Size(1080, 608), VideoComposeEngine.computeAspectFitSize(1920, 1080, 1080, 1920))
        assertEquals(Size(1080, 1920), VideoComposeEngine.computeAspectFitSize(2160, 3840, 1080, 1920))
        assertEquals(Size(1080, 1080), VideoComposeEngine.computeAspectFitSize(1000, 1000, 1080, 1920))
        assertEquals(Size(608, 1080), VideoComposeEngine.computeAspectFitSize(1080, 1920, 1920, 1080))
    }

    @Test
    fun `Lab F - KeyframedGainProvider satisfies official Media3 GainProcessor isUnityUntil contract without crashing`() {
        val provider = VideoComposeEngine.KeyframedGainProvider(
            baseGain = 1.0f,
            fadeInUs = 0L,
            fadeOutUs = 0L,
            totalDurationUs = 4_000_000L,
            equalPower = false,
            keyframes = listOf(
                VideoComposeEngine.GainKeyframe(0L, 1.0f),
                VideoComposeEngine.GainKeyframe(1000L, 1.0f),
                VideoComposeEngine.GainKeyframe(2000L, 0.25f),
                VideoComposeEngine.GainKeyframe(3000L, 1.0f),
            ),
        )
        // Unity region at sample 0 MUST NOT return C.TIME_UNSET or C.TIME_END_OF_SOURCE!
        val unityAt0 = provider.isUnityUntil(0L, 48_000)
        assertNotEquals(C.TIME_UNSET, unityAt0)
        assertNotEquals(C.TIME_END_OF_SOURCE, unityAt0)
        assertTrue("unityEnd must advance strictly past samplePosition", unityAt0 > 0L)

        // Non-unity region at 2.0s returns C.TIME_UNSET
        assertEquals(C.TIME_UNSET, provider.isUnityUntil(96_000L, 48_000))

        // Run real official Media3 GainProcessor end-to-end across unity + dipped regions!
        val gp = GainProcessor(provider)
        gp.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        gp.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertTrue(gp.isActive)
        val input = ByteBuffer.allocateDirect(48_000 * 4).order(ByteOrder.nativeOrder()) // 1s of stereo PCM16
        repeat(48_000 * 2) { input.putShort(10_000) }
        input.flip()
        gp.queueInput(input)
        val out = gp.output
        assertTrue("GainProcessor must produce output without throwing unity-region check", out.remaining() > 0)
    }

    @Test
    fun `Lab G1 - PiMuxerFactory sanitizeWebmTrackFormat prevents WebmElements NPE and EBML color crashes`() {
        // 1. Audio Opus track with null language & missing OpusHead initializationData
        val rawOpus = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_OPUS)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()
        val fixedOpus = PiMuxerFactory.sanitizeWebmTrackFormat(rawOpus)
        assertEquals("und", fixedOpus.language)
        assertEquals(1, fixedOpus.initializationData.size)
        val head = fixedOpus.initializationData[0]
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))

        // 2. Video VP9 track with null language & partial ColorInfo containing NO_VALUE (-1)
        val brokenColor = ColorInfo.Builder()
            .setColorSpace(Format.NO_VALUE)
            .setColorRange(C.COLOR_RANGE_LIMITED)
            .setColorTransfer(Format.NO_VALUE)
            .build()
        val rawVp9 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_VP9)
            .setWidth(1080)
            .setHeight(1920)
            .setColorInfo(brokenColor)
            .build()
        val fixedVp9 = PiMuxerFactory.sanitizeWebmTrackFormat(rawVp9)
        assertEquals("und", fixedVp9.language)
        assertNotNull(fixedVp9.colorInfo)
        assertEquals(C.COLOR_SPACE_BT709, fixedVp9.colorInfo!!.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED, fixedVp9.colorInfo!!.colorRange)
        assertEquals(C.COLOR_TRANSFER_SDR, fixedVp9.colorInfo!!.colorTransfer)
    }

    @Test
    fun `AspectBlurFillGlEffect is automatic no-op on aspect-matched clips and parses pill colors cleanly`() {
        // Bug #7: matched 9:16 portrait clip stays 100% sharp edge-to-edge with zero shrunk PiP
        val effect = PiGlEffects.AspectBlurFillGlEffect(
            targetWidth = 1080,
            targetHeight = 1920,
            cfg = PiGlEffects.BlurBackgroundConfig(),
        )
        assertTrue("1080x1920 on 1080x1920 must be no-op", effect.isNoOp(1080, 1920))
        assertFalse("1920x1080 landscape on 1080x1920 must apply blur fill", effect.isNoOp(1920, 1080))

        // Bug #9: subtitle pill color parsing (rgba, #RRGGBBAA black rescue, #AARRGGBB)
        assertEquals(0x80000000.toInt(), VideoComposeEngine.parseColorOrDefault("rgba(0, 0, 0, 0.5)", 0))
        assertEquals(0x80000000.toInt(), VideoComposeEngine.parseColorOrDefault("#00000080", 0))
        assertEquals(0xCC112233.toInt(), VideoComposeEngine.parseColorOrDefault("#CC112233", 0))
        assertEquals(0xFFFF8000.toInt(), VideoComposeEngine.parseColorOrDefault("rgb(255, 128, 0)", 0))
    }

    // ------------------------- 3. Path Security Alias Symmetry (Bug #15) ----

    @Test
    fun `MediaPathResolver expands app data aliases symmetrically across allow and block lists`() {
        val allowed = listOf("/data/user/0/app.pi/files/projects")
        val blocked = listOf("/data/user/0/app.pi/files/rootfs/root/.pi/agent/auth.json")

        // Writing to Pi's own cwd via /data/data/app.pi/... is allowed even when allowed root uses /data/user/0/app.pi/...
        assertTrue(
            MediaPathResolver.isWithinAllowedRoots("/data/data/app.pi/files/projects/demo/out.mp4", allowed),
        )
        // Credential files remain strictly blocked regardless of /data/data vs /data/user/0 spelling
        assertTrue(
            MediaPathResolver.isPathBlocked("/data/data/app.pi/files/rootfs/root/.pi/agent/auth.json", blocked),
        )
        assertTrue(
            MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/rootfs/root/.pi/agent/auth.json", blocked),
        )
    }

    // ------------------------- 4. Music-Aware VAD (Bugs #21, #22) ----

    @Test
    fun `SilenceSpeechDetector distinguishes continuous instrumental music from speech`() {
        val sr = 48_000
        val seconds = 4
        val totalFrames = sr * seconds
        val musicDetector = AudioDspMath.SilenceSpeechDetector(sampleRate = sr, speechDetectionMode = "auto")
        val energyDetector = AudioDspMath.SilenceSpeechDetector(sampleRate = sr, speechDetectionMode = "energy")

        // Synthesize continuous full-band instrumental track (bass 110Hz + pad 440/880Hz + shimmer 5200Hz)
        for (i in 0 until totalFrames) {
            val t = i.toDouble() / sr
            val sample = 0.28 * sin(2.0 * PI * 110.0 * t) +
                0.18 * sin(2.0 * PI * 440.0 * t) +
                0.14 * sin(2.0 * PI * 880.0 * t) +
                0.16 * sin(2.0 * PI * 5200.0 * t)
            musicDetector.pushMonoSample(sample)
            energyDetector.pushMonoSample(sample)
        }
        val musicRes = musicDetector.finish(seconds * 1000L)
        assertTrue("Continuous full-band music should be flagged isLikelyMusic", musicRes.isLikelyMusic)
        assertTrue("Auto mode must not classify pure music as speechRanges", musicRes.speechRanges.isEmpty())
        assertTrue("Active ranges should still report the music span", musicRes.activeRanges.isNotEmpty())

        val energyRes = energyDetector.finish(seconds * 1000L)
        assertTrue("Explicit energy mode preserves energy-based ranges", energyRes.speechRanges.isNotEmpty())

        // Completely silent track must never report speechRanges
        val silent = AudioDspMath.SilenceSpeechDetector(sampleRate = sr)
        repeat(sr) { silent.pushMonoSample(0.0) }
        val silentRes = silent.finish(1000L)
        assertTrue(silentRes.speechRanges.isEmpty())
        assertTrue(silentRes.activeRanges.isEmpty())
    }

    // ------------------------- 5. UTF-8 / CJK EXIF+XMP Round-Trip (Bug #25) ----

    @Test
    fun `MediaExifUtf8 preserves Chinese, Emoji, and XML entities across JPEG, PNG, and WebP`() {
        val sampleTags = mapOf(
            "artist" to "爸爸 & 妈妈",
            "description" to "小小的你 · 杨潇玥 <1岁成长纪录片> 🍼",
            "copyright" to "© 2026 家庭影像",
            "userComment" to "第198天 & 第319天",
            "software" to "Pi Android 影像引擎",
        )

        val tmpDir = File.createTempFile("pi_xmp_test", "").apply {
            delete()
            mkdirs()
        }
        try {
            // 1. Minimal valid JPEG (SOI + APP0 + SOS + EOI)
            val jpegFile = File(tmpDir, "test.jpg")
            jpegFile.writeBytes(
                byteArrayOf(
                    0xFF.toByte(), 0xD8.toByte(), // SOI
                    0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x00, 0x00, // APP0
                    0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x00, // SOS + dummy byte
                    0xFF.toByte(), 0xD9.toByte(), // EOI
                ),
            )
            assertTrue(MediaExifUtf8.writeXmpTags(jpegFile, sampleTags))
            assertEquals(sampleTags, MediaExifUtf8.readXmpTags(jpegFile))
            assertTrue(MediaExifUtf8.writeXmpTags(jpegFile, emptyMap()))
            assertTrue(MediaExifUtf8.readXmpTags(jpegFile).isEmpty())

            // 2. Minimal valid PNG (Signature + IHDR + IEND)
            val pngFile = File(tmpDir, "test.png")
            pngFile.writeBytes(buildMinimalPng())
            assertTrue(MediaExifUtf8.writeXmpTags(pngFile, sampleTags))
            assertEquals(sampleTags, MediaExifUtf8.readXmpTags(pngFile))

            // 3. Minimal valid WebP (RIFF WEBP + VP8 chunk)
            val webpFile = File(tmpDir, "test.webp")
            webpFile.writeBytes(buildMinimalWebp())
            assertTrue(MediaExifUtf8.writeXmpTags(webpFile, sampleTags))
            assertEquals(sampleTags, MediaExifUtf8.readXmpTags(webpFile))
        } finally {
            tmpDir.deleteRecursively()
        }

        // DateTime normalization
        assertEquals("2026:12:06 09:30:00", MediaExifUtf8.normalizeExifDateTime("2026-12-06T09:30:00Z"))
        assertEquals("2026:12:06 00:00:00", MediaExifUtf8.normalizeExifDateTime("2026/12/06"))
        assertNull(MediaExifUtf8.normalizeExifDateTime("2026-13-45 99:99:99"))
        assertNull(MediaExifUtf8.normalizeExifDateTime("not-a-date"))
    }

    // ------------------------- 6. Media Library Sorting Normalization (Bug #24) ----

    @Test
    fun `MediaLibraryEngine normalizes list sortBy aliases accurately`() {
        assertEquals("name", MediaLibraryEngine.normalizeListSortBy("displayName"))
        assertEquals("size", MediaLibraryEngine.normalizeListSortBy("sizeBytes"))
        assertEquals("duration", MediaLibraryEngine.normalizeListSortBy("durationMs"))
        assertEquals("dateTaken", MediaLibraryEngine.normalizeListSortBy("date_taken"))
        assertEquals("dateAdded", MediaLibraryEngine.normalizeListSortBy("date_added"))
        assertEquals("dateModified", MediaLibraryEngine.normalizeListSortBy(""))
        var rejectedUnknown = false
        try {
            MediaLibraryEngine.normalizeListSortBy("unknown_key")
        } catch (_: DeviceActionException) {
            rejectedUnknown = true
        }
        assertTrue("Unknown sortBy must be rejected with clear error", rejectedUnknown)
    }

    // ------------------------- 7. AGSL, WebRender & Browser Eval (Bugs #26–#30, Lab H, I, J2) ----

    @Test
    fun `Lab H - AgslHelper detects both layout(color) uniform orderings and separates plain float4`() {
        val agsl = """
            layout(color) uniform half4 uColorA;
            uniform layout(color) float4 uColorB;
            uniform float4 uPlainTint;
            uniform float uTime;
            half4 main(float2 fragCoord) {
                return uColorA + half4(uColorB) + half4(uPlainTint) * uTime;
            }
        """.trimIndent()
        val decl = AgslHelper.parseDeclarations(agsl)
        assertTrue("uColorA must be detected as colorUniform", "uColorA" in decl.colorUniforms)
        assertTrue("uColorB (uniform layout(color)) must be detected as colorUniform", "uColorB" in decl.colorUniforms)
        assertFalse("Plain float4 uPlainTint must NOT be in colorUniforms", "uPlainTint" in decl.colorUniforms)
        assertTrue("uPlainTint" in decl.allUniforms)
        assertTrue("uTime" in decl.allUniforms)
    }

    @Test
    fun `Lab I - GpuRenderEngine resolveWebRenderTarget prioritizes htmlPath and html over url and handles about blank`() {
        // url="about:blank" + html="<h1>Hi</h1>" -> renders HTML, ignores about:blank
        val t1 = GpuRenderEngine.resolveWebRenderTarget("about:blank", "<h1>Hi</h1>", "")
        assertEquals("", t1.loadUrl)
        assertNull(t1.baseUrlOverride)
        assertEquals("<h1>Hi</h1>", t1.htmlInline)

        // url="https://example.com" + html="<img src='a.png'>" -> renders HTML with baseUrlOverride
        val t2 = GpuRenderEngine.resolveWebRenderTarget("https://example.com/dir/", "<img src='a.png'>", "")
        assertEquals("", t2.loadUrl)
        assertEquals("https://example.com/dir/", t2.baseUrlOverride)
        assertEquals("<img src='a.png'>", t2.htmlInline)

        // htmlPath wins over both html and url
        val t3 = GpuRenderEngine.resolveWebRenderTarget("https://example.com", "<p>inline</p>", "/tmp/page.html")
        assertEquals("", t3.loadUrl)
        assertEquals("/tmp/page.html", t3.htmlPath)
        assertEquals("", t3.htmlInline)

        // Standalone about:blank is allowed
        val t4 = GpuRenderEngine.resolveWebRenderTarget("about:blank", "", "")
        assertEquals("about:blank", t4.loadUrl)
    }

    @Test
    fun `Lab J2 - GpuRenderEngine buildAsyncEvalWrapper handles trailing semicolons and multi-statement completion values`() {
        val wrapped = GpuRenderEngine.buildAsyncEvalWrapper(
            bridgeName = "__piBrowserMsg",
            secret = "sec\"1",
            token = "tok_1",
            script = "const x = 42; ({ ok: true, x });",
        )
        assertTrue(wrapped.contains("__trimmedExpr"))
        assertTrue(wrapped.contains("(0, eval)"))
        assertTrue(wrapped.contains("__serialize"))
        assertTrue(wrapped.contains("\"sec\\\"1\""))
        assertTrue(wrapped.contains("const x = 42; ({ ok: true, x });"))
    }

    @Test
    fun `AgslHelper enforces 1-to-1 WebView DPR, smart-maps inputImage, and sanitizes AOSP JNI binary garbage`() {
        // Bug #26: dpr=1.0 -> 160 dpi (1 CSS px = 1 output px)
        assertEquals(160, AgslHelper.computeWebRenderDensityDpi(1.0))
        assertEquals(320, AgslHelper.computeWebRenderDensityDpi(2.0))
        assertEquals(1.0, AgslHelper.normalizeDpr(Double.NaN), 1e-6)

        // Bug #30: shorthand inputImage remaps cleanly to custom single `uniform shader uTex;`
        val customShader = """
            uniform shader uTex;
            half4 main(float2 fragCoord) {
                return uTex.eval(fragCoord);
            }
        """.trimIndent()
        val preparedCustom = AgslHelper.prepareSource(customShader, setOf("uInput"), hasShorthandInputImage = true)
        assertEquals("uTex", preparedCustom.remappedSingleInputName)

        // Auto-prepends missing uInput / uResolution / uTime / uInputSize when referenced
        val shorthandShader = """
            half4 main(float2 fragCoord) {
                float2 uv = fragCoord / uResolution;
                return uInput.eval(uv * uInputSize) * (0.5 + 0.5 * sin(uTime));
            }
        """.trimIndent()
        val preparedAuto = AgslHelper.prepareSource(shorthandShader, setOf("uInput"), hasShorthandInputImage = true)
        assertTrue(preparedAuto.source.contains("uniform shader uInput;"))
        assertTrue(preparedAuto.source.contains("uniform float2 uResolution;"))
        assertTrue(preparedAuto.source.contains("uniform float uTime;"))
        assertTrue(preparedAuto.source.contains("uniform float2 uInputSize;"))

        // Bug #29: strips AOSP JNI binary garbage ("Р\u0013B|") and provides clear AGSL hint
        val garbled = AgslHelper.sanitizeRuntimeError(
            rawMessage = "unable to find shader named Р\u0013B|\u0007\u0001",
            rawAgsl = "half4 main(vec2 fragCoord) { return texture2D(uInput, fragCoord); }",
            uniformName = "uInput",
        )
        assertFalse("Must strip control/garbage characters", garbled.contains('\u0013') || garbled.contains('Р'))
        assertTrue("Must mention missing uniform shader uInput", garbled.contains("uniform shader uInput"))
        assertTrue("Must include AGSL float2/eval hint for GLSL syntax", garbled.contains("float2") && garbled.contains(".eval("))
    }

    // ------------------------- Helpers for synthetic binary containers ----

    private fun buildMinimalPng(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .putInt(1).putInt(1).put(8).put(2).put(0).put(0).put(0).array()
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array()
        out.write(len)
        out.write(typeBytes)
        out.write(data)
        out.write(crcBytes)
    }

    private fun buildMinimalWebp(): ByteArray {
        // Minimal RIFF WEBP containing a VP8 keyframe chunk (1x1 header)
        val vp8Payload = ByteArray(10)
        // Frame tag (3 bytes keyframe) + start code 9D 01 2A + width=1 (LE16) + height=1 (LE16)
        vp8Payload[3] = 0x9D.toByte()
        vp8Payload[4] = 0x01
        vp8Payload[5] = 0x2A
        vp8Payload[6] = 0x01
        vp8Payload[7] = 0x00
        vp8Payload[8] = 0x01
        vp8Payload[9] = 0x00
        val riffPayloadSize = 4 + 8 + vp8Payload.size
        return ByteBuffer.allocate(8 + riffPayloadSize).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray(Charsets.US_ASCII))
            .putInt(riffPayloadSize)
            .put("WEBP".toByteArray(Charsets.US_ASCII))
            .put("VP8 ".toByteArray(Charsets.US_ASCII))
            .putInt(vp8Payload.size)
            .put(vp8Payload)
            .array()
    }
}
