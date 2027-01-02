package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.SpeedProviderUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.ChannelMappingAudioProcessor
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.transformer.Composition
import app.pi.bridge.studio.PiStudioEngine
import app.pi.bridge.studio.StudioMedia3Effects
import app.pi.bridge.studio.StudioMedia3Pipeline
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTimelineIr
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-JVM unit tests for native Jetpack Media3 1.11.1 passthrough and bytecode-verified invariants
 * in [StudioMedia3Effects], [StudioTimelineIr], [StudioSmartPlanner], and [PiStudioEngine].
 */
@OptIn(UnstableApi::class)
class StudioMedia3EffectsTest {

    // ----------------------------------------- 1. Video Effects & Guards ----

    @Test
    fun `parseVideoEffects parses all 16 official Media3 GPU effects and clamps blur_bg scale safely`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "crop").put("left", -0.5).put("right", 0.5).put("bottom", -0.5).put("top", 0.5))
            .put(JSONObject().put("type", "scale_rotate").put("scaleX", 1.25).put("scaleY", 0.75).put("rotationDegrees", 90))
            .put(JSONObject().put("type", "fit").put("mode", "cover").put("width", 1080).put("height", 1920))
            .put(JSONObject().put("type", "lanczos").put("width", 1920).put("height", 1080).put("flexibleOrientation", true))
            .put(JSONObject().put("type", "brightness").put("value", 0.3).put("startMs", 500).put("endMs", 2500))
            .put(JSONObject().put("type", "contrast").put("value", -0.2))
            .put(JSONObject().put("type", "hsl").put("hue", 15).put("saturation", 25).put("lightness", -10))
            .put(JSONObject().put("type", "rgb").put("red", 1.1).put("green", 0.95).put("blue", 0.85))
            .put(JSONObject().put("type", "filter").put("mode", "grayscale"))
            .put(JSONObject().put("type", "lut").put("path", "/workspace/film.cube"))
            .put(JSONObject().put("type", "blur").put("sigma", 12.0).put("numStdDev", 2.5))
            .put(JSONObject().put("type", "blur_bg").put("sigma", 24.0).put("scaleX", 0.05).put("scaleY", 2.0))
            .put(JSONObject().put("type", "alpha").put("value", 0.65))
            .put(JSONObject().put("type", "fps").put("targetFps", 24.0))
            .put(JSONObject().put("type", "text").put("text", "LIVE").put("color", "#FF0000").put("backgroundColor", "#80000000").put("sizePx", 64).put("bold", true).put("x", 0.5).put("y", 0.8))
            .put(JSONObject().put("type", "image").put("path", "/workspace/logo.png").put("x", -0.7).put("y", -0.7).put("alpha", 0.8))

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val specs = StudioMedia3Effects.parseVideoEffects(arr, "effects", issues)

        assertTrue("Expected zero lint issues, got: $issues", issues.isEmpty())
        assertEquals(16, specs.size)
        assertEquals(StudioMedia3Effects.SUPPORTED_VIDEO_EFFECT_TYPES, specs.map { it.type }.toSet())

        val brightness = specs.first { it.type == "brightness" }
        assertEquals(500L, brightness.startMs)
        assertEquals(2500L, brightness.endMs)
        assertTrue(brightness.requiresSdrToneMap())

        // hsl now uses HDR-safe Rec.709/BT.2020 multiplicative RgbMatrix
        assertFalse(specs.first { it.type == "hsl" }.requiresSdrToneMap())

        // blur_bg preserves user scaleX/scaleY within valid (0.05..1.0) bounds without silently altering framing
        val blurBg = specs.first { it.type == "blur_bg" }
        assertEquals(0.05f, blurBg.scaleX, 1e-4f)
        assertEquals(1.0f, blurBg.scaleY, 1e-4f)

        // RgbFilter(grayscale) supports native HDR (Rec.2020 matrix), while filter(inverted) requires SDR tone-map
        assertFalse(specs.first { it.type == "filter" }.requiresSdrToneMap())
        assertTrue(StudioMedia3Effects.VideoEffectSpec(type = "filter", mode = "inverted").requiresSdrToneMap())
    }

    @Test
    fun `parseVideoEffects rejects invalid definitions and unsafe TimestampWrapper targets`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "unknown_fx"))
            .put(JSONObject().put("type", "brightness").put("startMs", 2000).put("endMs", 1000))
            .put(JSONObject().put("type", "fps").put("targetFps", 12).put("startMs", 0).put("endMs", 1000))
            .put(JSONObject().put("type", "crop").put("left", -0.5).put("right", 0.5).put("startMs", 100).put("endMs", 500))
            .put(JSONObject().put("type", "crop").put("left", 0.5).put("right", -0.5))
            .put(JSONObject().put("type", "lut"))
            .put(JSONObject().put("type", "text").put("text", "   "))
            .put(JSONObject().put("type", "filter").put("mode", "sepia"))
            .put(JSONObject().put("type", "lanczos").put("width", 0).put("height", 1080))

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val specs = StudioMedia3Effects.parseVideoEffects(arr, "effects", issues)

        assertTrue(specs.isEmpty())
        assertEquals(
            setOf(
                "unsupported-video-effect",
                "invalid-effect-range",
                "invalid-timestamp-wrapper",
                "invalid-crop-bounds",
                "missing-effect-path",
                "missing-effect-text",
                "invalid-filter-mode",
                "invalid-lanczos-size",
            ),
            issues.map { it.rule }.toSet(),
        )
        assertTrue(issues.all { it.severity == "error" })
    }

    // ----------------------------------------- 2. Audio Processors ----

    @Test
    fun `buildAudioProcessors instantiates all 5 official Media3 audio processors directly`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "skip_silence").put("minSilenceMs", 180).put("silenceThreshold", 900))
            .put(JSONObject().put("type", "pitch").put("pitch", 1.25).put("outputSampleRateHz", 48000))
            .put(JSONObject().put("type", "channel_mix").put("mode", "mono"))
            .put(JSONObject().put("type", "channel_mix").put("mode", "stereo"))
            .put(
                JSONObject()
                    .put("type", "channel_mix")
                    .put("mode", "matrix")
                    .put("inputChannels", 2)
                    .put("outputChannels", 2)
                    .put("matrix", JSONArray().put(0.8).put(0.2).put(0.2).put(0.8)),
            )
            .put(JSONObject().put("type", "channel_map").put("channels", JSONArray().put(0).put(0)))
            .put(
                JSONObject()
                    .put("type", "gain_curve")
                    .put("gain", 0.5)
                    .put(
                        "fades",
                        JSONArray()
                            .put(JSONObject().put("startMs", 0).put("durationMs", 1000).put("mode", "in_linear")),
                    ),
            )

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val specs = StudioMedia3Effects.parseAudioEffects(arr, "audioEffects", issues)
        assertTrue("Expected zero lint issues, got: $issues", issues.isEmpty())

        val processors = StudioMedia3Effects.buildAudioProcessors(specs)
        assertEquals(8, processors.size)
        assertTrue(processors[0] is SilenceSkippingAudioProcessor)
        assertTrue(processors[1] is SonicAudioProcessor)
        assertTrue(processors[2] is ChannelMixingAudioProcessor)
        assertTrue(processors[3] is ChannelMixingAudioProcessor)
        assertTrue(processors[4] is ChannelMixingAudioProcessor)
        assertTrue(processors[5] is ChannelMappingAudioProcessor)
        assertTrue(processors[6] is GainProcessor)
        assertTrue(processors[7] is GainProcessor)
    }

    @Test
    fun `gain_curve chains two official GainProcessors only when baseGain is between 0 and 1 with fades`() {
        val fade = listOf(StudioMedia3Effects.FadeSpanSpec(startMs = 0L, durationMs = 1000L, mode = "in_linear"))
        val unityWithFade = StudioMedia3Effects.buildAudioProcessors(
            listOf(StudioMedia3Effects.AudioEffectSpec(type = "gain_curve", gain = 1.0f, fades = fade)),
        )
        assertEquals(1, unityWithFade.size)
        assertTrue(unityWithFade[0] is GainProcessor)

        val attenuatedNoFade = StudioMedia3Effects.buildAudioProcessors(
            listOf(StudioMedia3Effects.AudioEffectSpec(type = "gain_curve", gain = 0.5f, fades = emptyList())),
        )
        assertEquals(1, attenuatedNoFade.size)
        assertTrue(attenuatedNoFade[0] is GainProcessor)

        val mutedWithFade = StudioMedia3Effects.buildAudioProcessors(
            listOf(StudioMedia3Effects.AudioEffectSpec(type = "gain_curve", gain = 0.0f, fades = fade)),
        )
        assertEquals(1, mutedWithFade.size)
        assertTrue(mutedWithFade[0] is GainProcessor)

        val attenuatedWithFade = StudioMedia3Effects.buildAudioProcessors(
            listOf(StudioMedia3Effects.AudioEffectSpec(type = "gain_curve", gain = 0.5f, fades = fade)),
        )
        assertEquals(2, attenuatedWithFade.size)
        assertTrue(attenuatedWithFade[0] is GainProcessor)
        assertTrue(attenuatedWithFade[1] is GainProcessor)
    }

    @Test
    fun `parseAudioEffects validates unsupported type, missing channel map, and bad or negative matrix`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "reverb_custom"))
            .put(JSONObject().put("type", "channel_map"))
            .put(
                JSONObject()
                    .put("type", "channel_mix")
                    .put("mode", "matrix")
                    .put("inputChannels", 2)
                    .put("outputChannels", 2)
                    .put("matrix", JSONArray().put(1.0).put(-0.5).put(0.0).put(1.0)),
            )

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        assertTrue(StudioMedia3Effects.parseAudioEffects(arr, "audioEffects", issues).isEmpty())
        assertEquals(
            setOf("unsupported-audio-effect", "missing-channel-map", "invalid-channel-matrix"),
            issues.map { it.rule }.toSet(),
        )
    }

    // ----------------------------------------- 3. SpeedProvider + Official SpeedProviderUtil ----

    @Test
    fun `buildSpeedProvider satisfies official Media3 SpeedProviderMapper and SpeedProviderUtil`() {
        // 0..2s @ 1.0x (2s) + 2..4s @ 0.5x (4s) + 4..8s @ 2.0x (2s) => exact 8s output
        val arr = JSONArray()
            .put(JSONObject().put("startMs", 2000).put("endMs", 4000).put("speed", 0.5))
            .put(JSONObject().put("startMs", 4000).put("speed", 2.0))

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val segments = StudioMedia3Effects.parseSpeedSegments(arr, "clips[0].speedSegments", issues)
        assertTrue(issues.isEmpty())

        val provider = StudioMedia3Effects.buildSpeedProvider(1.0f, segments)
        assertNotNull(provider)
        assertEquals(1.0f, provider!!.getSpeed(0L), 1e-4f)
        assertEquals(2_000_000L, provider.getNextSpeedChangeTimeUs(0L))
        assertEquals(0.5f, provider.getSpeed(2_000_000L), 1e-4f)
        assertEquals(4_000_000L, provider.getNextSpeedChangeTimeUs(2_000_000L))
        assertEquals(2.0f, provider.getSpeed(4_500_000L), 1e-4f)
        assertEquals(C.TIME_UNSET, provider.getNextSpeedChangeTimeUs(4_500_000L))

        // Direct validation through Media3's OWN internal SpeedProviderMapper
        val mapper = SpeedProviderUtil.SpeedProviderMapper(provider)
        assertEquals(2_000_000L, mapper.getAdjustedTimeUs(2_000_000L))
        assertEquals(6_000_000L, mapper.getAdjustedTimeUs(4_000_000L))
        assertEquals(8_000_000L, mapper.getAdjustedTimeUs(8_000_000L))
        assertEquals(8000L, StudioMedia3Effects.computeSpeedMappedDurationMs(8000L, 1.0f, segments))
        // Reverse mapping for studio still() seeking: output 6000ms -> source 4000ms!
        assertEquals(4000L, StudioMedia3Effects.mapOutputTimeToSourceMs(6000L, 1.0f, segments))
        assertNull(StudioMedia3Effects.buildSpeedProvider(1.0f, emptyList()))
    }

    // ----------------------------------------- 4. Adobe .cube 3D LUT Parser ----

    @Test
    fun `parseAdobeCubeLut handles tabs, exact cube r g b axis order, and preserves full 65x65x65 cube`() {
        val cube2 = """
            # Tab-separated header
            TITLE "Unit Test"
            LUT_3D_SIZE	2
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()
        val c2 = StudioMedia3Effects.parseAdobeCubeLut(cube2)
        assertEquals(2, c2.size)
        assertEquals(0xFFFF0000.toInt(), c2[1][0][0])
        assertEquals(0xFF00FF00.toInt(), c2[0][1][0])
        assertEquals(0xFF0000FF.toInt(), c2[0][0][1])
        assertEquals(0xFFFFFFFF.toInt(), c2[1][1][1])

        // 65-point cube passes exact 65^3 precision directly to Media3 SingleColorLut.createFromCube
        val sb = StringBuilder("LUT_3D_SIZE 65\n")
        for (b in 0 until 65) {
            for (g in 0 until 65) {
                for (r in 0 until 65) {
                    sb.append(r / 64f).append(' ').append(g / 64f).append(' ').append(b / 64f).append('\n')
                }
            }
        }
        val c65 = StudioMedia3Effects.parseAdobeCubeLut(sb.toString())
        assertEquals(65, c65.size)
        assertEquals(0xFF000000.toInt(), c65[0][0][0])
        assertEquals(0xFFFF0000.toInt(), c65[64][0][0])
        assertEquals(0xFFFFFFFF.toInt(), c65[64][64][64])
    }

    @Test
    fun `parseAdobeCubeLut rejects 1D LUT and mismatched row counts`() {
        try {
            StudioMedia3Effects.parseAdobeCubeLut("LUT_1D_SIZE 2\n0.0 0.0 0.0\n1.0 1.0 1.0\n")
            fail("Expected BAD_REQUEST for 1D LUT")
        } catch (e: DeviceActionException) {
            assertEquals(DeviceDenial.BAD_REQUEST, e.denial.code)
        }
        try {
            StudioMedia3Effects.parseAdobeCubeLut("LUT_3D_SIZE 2\n0.0 0.0 0.0\n1.0 1.0 1.0\n")
            fail("Expected BAD_REQUEST for truncated 3D LUT")
        } catch (e: DeviceActionException) {
            assertEquals(DeviceDenial.BAD_REQUEST, e.denial.code)
        }
    }

    // ----------------------------------------- 5. Timeline IR, SmartPlanner & HDR ----

    private fun sampleSdrProbe(durationMs: Long = 5000L) = StudioSmartPlanner.StreamProbe(
        valid = true, hasVideo = true, hasAudio = true,
        width = 1080, height = 1920, rotation = 0, durationMs = durationMs,
        videoMime = "video/avc", audioMime = "audio/mp4a-latm",
        colorTransfer = C.COLOR_TRANSFER_SDR, decoderSupported = true,
    )

    private fun sampleHdrProbe(durationMs: Long = 5000L) = sampleSdrProbe(durationMs).copy(
        videoMime = "video/hevc", colorTransfer = C.COLOR_TRANSFER_HLG,
    )

    @Test
    fun `timeline JSON, SmartPlanner Tier routing, HDR auto tone-map, and verifyTimesMs work end-to-end`() {
        val cleanSpec = JSONObject().put("clips", JSONArray().put(JSONObject().put("source", "/workspace/a.mp4")))
        val cleanIr = StudioTimelineIr.parseTimelineJson(cleanSpec)
        val cleanPass = StudioSmartPlanner.evaluatePassthrough(cleanIr, listOf(sampleSdrProbe()), explicitResize = false)
        assertTrue(cleanPass.canTransmuxVideo)
        assertTrue(cleanPass.canTransmuxAudio)
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(cleanIr, cleanPass))

        val fxSpec = JSONObject(cleanSpec.toString())
            .put("hdrMode", "tone_map")
            .put("iFrameIntervalSec", 2.0)
            .put("maxBFrames", 2)
            .put("effects", JSONArray().put(JSONObject().put("type", "contrast").put("value", 0.25)))
            .put("audioEffects", JSONArray().put(JSONObject().put("type", "skip_silence")))
        fxSpec.getJSONArray("clips").getJSONObject(0)
            .put("inMs", 0).put("outMs", 4000)
            .put("speedSegments", JSONArray().put(JSONObject().put("startMs", 0).put("endMs", 4000).put("speed", 2.0)))
        val fxIr = StudioTimelineIr.parseTimelineJson(fxSpec)
        assertFalse(fxIr.hasBlockingErrors())
        assertEquals(2000L, fxIr.videoClips[0].durationMs)
        assertNotEquals(cleanIr.contentFingerprint(), fxIr.contentFingerprint())
        val fxPass = StudioSmartPlanner.evaluatePassthrough(fxIr, listOf(sampleSdrProbe()), explicitResize = false)
        assertFalse(fxPass.canTransmuxVideo)
        assertEquals(StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE, StudioSmartPlanner.selectTier(fxIr, fxPass))

        // Audio-only effect keeps video transmuxing while re-encoding audio
        val audioFxSpec = JSONObject(cleanSpec.toString())
            .put("audioEffects", JSONArray().put(JSONObject().put("type", "pitch").put("pitch", 1.1)))
        val audioFxPass = StudioSmartPlanner.evaluatePassthrough(
            StudioTimelineIr.parseTimelineJson(audioFxSpec), listOf(sampleSdrProbe()), explicitResize = false,
        )
        assertTrue(audioFxPass.canTransmuxVideo)
        assertFalse(audioFxPass.canTransmuxAudio)

        // HDR safety: HDR-capable blur/grayscale keep HDR; SDR-only LUT forces OpenGL tone-map even if hdrMode="keep"
        val hdrProbe = listOf(sampleHdrProbe())
        val hdrGrayIr = StudioTimelineIr.parseTimelineJson(
            JSONObject(cleanSpec.toString()).put("effects", JSONArray().put(JSONObject().put("type", "filter").put("mode", "grayscale"))),
        )
        assertEquals(Composition.HDR_MODE_KEEP_HDR, PiStudioEngine.resolveCompositionHdrMode(hdrGrayIr, hdrProbe, false))

        val hdrLutIr = StudioTimelineIr.parseTimelineJson(
            JSONObject(cleanSpec.toString())
                .put("hdrMode", "keep")
                .put("effects", JSONArray().put(JSONObject().put("type", "lut").put("path", "/workspace/look.cube"))),
        )
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            PiStudioEngine.resolveCompositionHdrMode(hdrLutIr, hdrProbe, false),
        )

        // Explicit verifyTimesMs clamping
        val times = PiStudioEngine.parseVerifyFrameTimes(
            JSONObject().put("verifyTimesMs", JSONArray().put(1500).put(300).put(99999).put(300)),
            durationMs = 5000L,
        )
        assertEquals(listOf(300L, 1500L, 4920L), times)
        StudioSmartPlanner.clearProbeCache()
    }

    // ----------------------------------------- 6. Audit Fixes & Media3 1.11.1 Edge Cases ----

    @Test
    fun `gain_curve rejects gain above 1_0 to prevent Media3 GainProcessor short wrap-around`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "gain_curve").put("gain", 1.5))
            .put(JSONObject().put("type", "gain_curve").put("gain", -0.1))
        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        assertTrue(StudioMedia3Effects.parseAudioEffects(arr, "audioEffects", issues).isEmpty())
        assertEquals(2, issues.size)
        assertTrue(issues.all { it.rule == "invalid-gain-curve" && it.severity == "error" })
    }

    @Test
    fun `flattenSlowMotion rejects trim and multi-clip timelines per Media3 EditedMediaItem contract`() {
        val trimmedSpec = JSONObject().put(
            "clips",
            JSONArray().put(
                JSONObject()
                    .put("source", "/workspace/slomo.mp4")
                    .put("inMs", 500)
                    .put("flattenSlowMotion", true),
            ),
        )
        val trimmedIr = StudioTimelineIr.parseTimelineJson(trimmedSpec)
        assertTrue(trimmedIr.hasBlockingErrors())
        assertTrue(trimmedIr.issues.any { it.rule == "flatten-slow-motion-with-trim" })

        val multiSpec = JSONObject().put(
            "clips",
            JSONArray()
                .put(JSONObject().put("source", "/workspace/slomo.mp4").put("flattenSlowMotion", true))
                .put(JSONObject().put("source", "/workspace/b.mp4")),
        )
        val multiIr = StudioTimelineIr.parseTimelineJson(multiSpec)
        assertTrue(multiIr.hasBlockingErrors())
        assertTrue(multiIr.issues.any { it.rule == "flatten-slow-motion-multi-clip" })
    }

    @Test
    fun `speedSegments with explicit durationMs computes outMs via mapOutputTimeToSourceMs`() {
        // 0..2s @ 0.5x (outputs 4s) + 2..end @ 2.0x => 5s output requires 2s + 2s = 4s source!
        val spec = JSONObject().put(
            "clips",
            JSONArray().put(
                JSONObject()
                    .put("source", "/workspace/a.mp4")
                    .put("inMs", 1000)
                    .put("durationMs", 5000)
                    .put(
                        "speedSegments",
                        JSONArray()
                            .put(JSONObject().put("startMs", 0).put("endMs", 2000).put("speed", 0.5))
                            .put(JSONObject().put("startMs", 2000).put("speed", 2.0)),
                    ),
            ),
        )
        val ir = StudioTimelineIr.parseTimelineJson(spec)
        assertFalse(ir.hasBlockingErrors())
        assertEquals(5000L, ir.videoClips[0].outMs)
        assertTrue(StudioMedia3Effects.hasSpeedUp(1.0f, ir.videoClips[0].speedSegments))
        assertFalse(StudioMedia3Effects.hasSpeedUp(0.5f, emptyList()))
    }

    @Test
    fun `custom encoder flags disable Tier 0 passthrough and update contentFingerprint`() {
        val baseSpec = JSONObject().put("clips", JSONArray().put(JSONObject().put("source", "/workspace/a.mp4")))
        val baseIr = StudioTimelineIr.parseTimelineJson(baseSpec)
        for ((k, v) in listOf(
            "iFrameIntervalSec" to 1.0,
            "maxBFrames" to 0,
            "portraitEncoding" to true,
            "retainUltraHdr" to true,
        )) {
            val modified = JSONObject(baseSpec.toString()).put(k, v)
            val ir = StudioTimelineIr.parseTimelineJson(modified)
            val pass = StudioSmartPlanner.evaluatePassthrough(ir, listOf(sampleSdrProbe()), explicitResize = false)
            assertFalse("Expected passthrough disabled when $k=$v", pass.canTransmuxVideo)
            assertEquals("custom_encoder_settings", pass.reason)
            assertNotEquals("Expected fingerprint change when $k=$v", baseIr.contentFingerprint(), ir.contentFingerprint())
        }
    }

    @Test
    fun `HDR static text, simple FrameDrop, channel_mix mode validation, and inclusive isActiveAt work accurately`() {
        // Static TextOverlay natively supports HDR; SDR BitmapOverlay requires SDR tone-map
        assertFalse(StudioMedia3Effects.VideoEffectSpec(type = "text", text = "TITLE").requiresSdrToneMap())
        assertTrue(StudioMedia3Effects.VideoEffectSpec(type = "image", path = "/workspace/a.png").requiresSdrToneMap())

        // channel_mix rejects unknown modes while accepting mono/stereo/pan/matrix
        val badMixIssues = mutableListOf<StudioTimelineIr.LintIssue>()
        assertTrue(
            StudioMedia3Effects.parseAudioEffects(
                JSONArray().put(JSONObject().put("type", "channel_mix").put("mode", "surround_99")),
                "audioEffects",
                badMixIssues,
            ).isEmpty(),
        )
        assertEquals(listOf("invalid-channel-mix-mode"), badMixIssues.map { it.rule })

        // FrameDropEffect simple integer divisor detection
        assertTrue(StudioMedia3Effects.shouldUseSimpleFrameDrop(60f, 30f))
        assertTrue(StudioMedia3Effects.shouldUseSimpleFrameDrop(60f, 15f))
        assertFalse(StudioMedia3Effects.shouldUseSimpleFrameDrop(60f, 24f))
        assertFalse(StudioMedia3Effects.shouldUseSimpleFrameDrop(30f, 60f))
        assertFalse(StudioMedia3Effects.shouldUseSimpleFrameDrop(0f, 30f))

        // Timed effect inclusive window evaluation matching Media3 TimestampWrapperShaderProgram
        val timed = StudioMedia3Effects.VideoEffectSpec(type = "contrast", value = 0.3f, startMs = 1000L, endMs = 3000L)
        assertFalse(timed.isActiveAt(999L))
        assertTrue(timed.isActiveAt(1000L))
        assertTrue(timed.isActiveAt(3000L))
        assertFalse(timed.isActiveAt(3001L))
    }

    // ----------------------------------------- 7. Tier-1 Media3 Pipeline Upgrade Verification ----

    private fun applyColMajor4x4(m: FloatArray, r: Float, g: Float, b: Float): FloatArray {
        val outR = m[0] * r + m[4] * g + m[8] * b + m[12]
        val outG = m[1] * r + m[5] * g + m[9] * b + m[13]
        val outB = m[2] * r + m[6] * g + m[10] * b + m[14]
        return floatArrayOf(outR, outG, outB)
    }

    @Test
    fun `hsl RgbMatrix keeps neutral gray walls invariant and uses BT709 for SDR and BT2020 for HDR`() {
        // Gray-wall invariance across aggressive saturation & hue values (fixes Media3 HslAdjustment bug!)
        for (useHdr in listOf(false, true)) {
            for (sat in listOf(-100f, -16f, 0f, 5f, 16f, 50f, 100f)) {
                for (hue in listOf(0f, 45f, 120f, -90f, 360f)) {
                    val m = StudioMedia3Effects.buildHslRgbMatrix(hueDegrees = hue, saturation = sat, lightness = 0f, useHdr = useHdr)
                    for (v in listOf(0.15f, 0.5f, 0.85f)) {
                        val rgb = applyColMajor4x4(m, v, v, v)
                        assertEquals("Gray R invariance failed (hdr=$useHdr, sat=$sat, hue=$hue)", v, rgb[0], 1e-4f)
                        assertEquals("Gray G invariance failed (hdr=$useHdr, sat=$sat, hue=$hue)", v, rgb[1], 1e-4f)
                        assertEquals("Gray B invariance failed (hdr=$useHdr, sat=$sat, hue=$hue)", v, rgb[2], 1e-4f)
                    }
                }
            }
        }

        // saturation = -100 produces exact BT.709 (SDR) vs BT.2020 (HDR) luminance
        val graySdr = applyColMajor4x4(StudioMedia3Effects.buildHslRgbMatrix(0f, -100f, 0f, useHdr = false), 1f, 0f, 0f)
        assertEquals(0.2126f, graySdr[0], 1e-4f)
        assertEquals(0.2126f, graySdr[1], 1e-4f)
        assertEquals(0.2126f, graySdr[2], 1e-4f)

        val grayHdr = applyColMajor4x4(StudioMedia3Effects.buildHslRgbMatrix(0f, -100f, 0f, useHdr = true), 1f, 0f, 0f)
        assertEquals(0.2627f, grayHdr[0], 1e-4f)
        assertEquals(0.2627f, grayHdr[1], 1e-4f)
        assertEquals(0.2627f, grayHdr[2], 1e-4f)

        // hue = 120° Rodrigues rotation around (1,1,1)/sqrt(3) maps pure Red -> pure Green
        val rot120 = applyColMajor4x4(StudioMedia3Effects.buildHslRgbMatrix(120f, 0f, 0f, useHdr = false), 1f, 0f, 0f)
        assertEquals(0f, rot120[0], 1e-4f)
        assertEquals(1f, rot120[1], 1e-4f)
        assertEquals(0f, rot120[2], 1e-4f)

        // HDR clip + hsl stays native HDR (no forced SDR tone-mapping)
        val hdrHslIr = StudioTimelineIr.parseTimelineJson(
            JSONObject()
                .put("clips", JSONArray().put(JSONObject().put("source", "/workspace/hdr.mp4")))
                .put("effects", JSONArray().put(JSONObject().put("type", "hsl").put("saturation", 20))),
        )
        assertEquals(Composition.HDR_MODE_KEEP_HDR, PiStudioEngine.resolveCompositionHdrMode(hdrHslIr, listOf(sampleHdrProbe()), false))
    }

    @Test
    fun `dynamic MatrixTransformation keyframes interpolate Ken Burns and preserve isotropic 16to9 rotation`() {
        val arr = JSONArray().put(
            JSONObject()
                .put("type", "scale_rotate")
                .put("easing", "ease_in_out")
                .put("from", JSONObject().put("scale", 1.0).put("translateX", 0.0).put("pivotX", 0.2).put("pivotY", -0.3))
                .put("to", JSONObject().put("scale", 1.4).put("translateX", 0.2).put("pivotX", 0.2).put("pivotY", -0.3)),
        )
        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val specs = StudioMedia3Effects.parseVideoEffects(arr, "effects", issues)
        assertTrue("Expected zero issues, got: $issues", issues.isEmpty())
        val spec = specs[0]
        assertTrue(spec.usesDynamicMatrixTransform())
        assertTrue(spec.isTimeVarying())

        val startTf = StudioMedia3Effects.evaluateTransformAt(spec, 0L, 4000L)
        val midTf = StudioMedia3Effects.evaluateTransformAt(spec, 2000L, 4000L)
        val endTf = StudioMedia3Effects.evaluateTransformAt(spec, 4000L, 4000L)
        assertEquals(1.0f, startTf.scaleX, 1e-4f)
        assertEquals(1.2f, midTf.scaleX, 1e-4f)
        assertEquals(1.4f, endTf.scaleX, 1e-4f)
        assertEquals(0.1f, midTf.translateX, 1e-4f)

        // Pivot invariance: point (px, py) maps strictly to (px + tx, py + ty) under any scale & rotation
        val ar = 16f / 9f
        val m = StudioMedia3Effects.computeDynamicTransformMatrix3x3(
            scaleX = 1.5f, scaleY = 1.5f, rotationDegrees = 90f,
            translateX = 0.25f, translateY = -0.15f,
            pivotX = 0.2f, pivotY = -0.3f,
            flipX = false, flipY = false, aspectRatio = ar,
        )
        val px = 0.2f
        val py = -0.3f
        assertEquals(px + 0.25f, m[0] * px + m[1] * py + m[2], 1e-4f)
        assertEquals(py - 0.15f, m[3] * px + m[4] * py + m[5], 1e-4f)

        // Isotropic 90° rotation on 16:9: horizontal unit physical vector (1/ar, 0) maps to vertical unit (0, 1)
        val mRot90 = StudioMedia3Effects.computeDynamicTransformMatrix3x3(
            scaleX = 1f, scaleY = 1f, rotationDegrees = 90f,
            translateX = 0f, translateY = 0f, pivotX = 0f, pivotY = 0f,
            flipX = false, flipY = false, aspectRatio = ar,
        )
        assertEquals(0f, mRot90[0] * (1f / ar), 1e-4f)
        assertEquals(1f, mRot90[3] * (1f / ar), 1e-4f)
    }

    @Test
    fun `timed overlay batching preserves Z-order and dynamic OverlaySettings handles fades and window hiding`() {
        val t1 = StudioMedia3Effects.VideoEffectSpec(type = "text", text = "A", startMs = 0L, endMs = 1000L, fadeInMs = 200L, fadeOutMs = 200L)
        val t2 = StudioMedia3Effects.VideoEffectSpec(type = "text", text = "B", startMs = 1200L, endMs = 2500L)
        val img = StudioMedia3Effects.VideoEffectSpec(type = "image", path = "/w/logo.png", startMs = 500L, endMs = 1500L)
        val t3 = StudioMedia3Effects.VideoEffectSpec(type = "text", text = "C", startMs = 1400L, endMs = 3000L)

        // t1 (0..1000) and t2 (1200..2500) are sequential same-type -> pack into 1 slot.
        val seqSlots = StudioMedia3Effects.packOverlaySlotsPreservingZOrder(listOf(t1, t2))
        assertEquals(1, seqSlots.size)
        assertEquals(listOf("A", "B"), seqSlots[0].map { it.text })

        // t3 (1400..3000) overlaps img (500..1500) which has HIGHER Z than t1, so t3 MUST NOT pack below img!
        val zSlots = StudioMedia3Effects.packOverlaySlotsPreservingZOrder(listOf(t1, img, t3))
        assertEquals(3, zSlots.size)
        assertEquals("text", zSlots[0][0].type)
        assertEquals("image", zSlots[1][0].type)
        assertEquals("text", zSlots[2][0].type)

        // Fade-in, steady, fade-out, and out-of-window hiding
        assertNull(StudioMedia3Effects.evaluateOverlayAt(t1, 1001L, 3000L))
        assertEquals(0.5f, StudioMedia3Effects.evaluateOverlayAt(t1, 100L, 3000L)!!.alpha, 1e-4f)
        assertEquals(1.0f, StudioMedia3Effects.evaluateOverlayAt(t1, 500L, 3000L)!!.alpha, 1e-4f)
        assertEquals(0.5f, StudioMedia3Effects.evaluateOverlayAt(t1, 900L, 3000L)!!.alpha, 1e-4f)
    }

    @Test
    fun `parseAdobeCubeLut trilinearly resamples non-unit DOMAIN_MIN and DOMAIN_MAX onto 0_1 lattice`() {
        // Linear ramp defined only over domain [0.2, 0.8] -> input 0.5 maps to midpoint 0.5, input <=0.2 clamps to 0, >=0.8 clamps to 1
        val cube = """
            LUT_3D_SIZE 2
            DOMAIN_MIN 0.2 0.2 0.2
            DOMAIN_MAX 0.8 0.8 0.8
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()
        val resampled = StudioMedia3Effects.parseAdobeCubeLut(cube)
        assertTrue(resampled.size >= 17)
        val mid = resampled.size / 2
        val midArgb = resampled[mid][mid][mid]
        val midR = (midArgb ushr 16) and 0xFF
        assertTrue("Expected midpoint red ~128, got $midR", midR in 125..130)
        // Corner at 0.0 (< 0.2) clamps to black; corner at 1.0 (> 0.8) clamps to white
        assertEquals(0xFF000000.toInt(), resampled[0][0][0])
        assertEquals(0xFFFFFFFF.toInt(), resampled[resampled.lastIndex][resampled.lastIndex][resampled.lastIndex])
    }

    @Test
    fun `channel_mix pan computes constant-power stereo coefficients and skip_silence warns on video timelines`() {
        val leftStereo = StudioMedia3Effects.computeConstantPowerPanCoeffs(2, -1f)
        assertEquals(1f, leftStereo[0], 1e-4f) // L->L
        assertEquals(0f, leftStereo[1], 1e-4f) // L->R
        assertEquals(0f, leftStereo[3], 1e-4f) // R->R

        val centerStereo = StudioMedia3Effects.computeConstantPowerPanCoeffs(2, 0f)
        assertEquals(1f, centerStereo[0], 1e-4f)
        assertEquals(1f, centerStereo[3], 1e-4f)

        val centerMono = StudioMedia3Effects.computeConstantPowerPanCoeffs(1, 0f)
        assertEquals(0.7071f, centerMono[0], 1e-3f)
        assertEquals(0.7071f, centerMono[1], 1e-3f)

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val panSpecs = StudioMedia3Effects.parseAudioEffects(
            JSONArray().put(JSONObject().put("type", "channel_mix").put("mode", "pan").put("pan", 0.5)),
            "audioEffects",
            issues,
        )
        assertTrue(issues.isEmpty())
        val procs = StudioMedia3Effects.buildAudioProcessors(panSpecs)
        assertEquals(1, procs.size)
        assertTrue(procs[0] is ChannelMixingAudioProcessor)

        // skip_silence emits A/V desync warning on MP4 video timelines, NOT on m4a audio-only exports
        val videoSkipIr = StudioTimelineIr.parseTimelineJson(
            JSONObject()
                .put("clips", JSONArray().put(JSONObject().put("source", "/w/a.mp4")))
                .put("audioEffects", JSONArray().put(JSONObject().put("type", "skip_silence"))),
        )
        assertTrue(videoSkipIr.issues.any { it.rule == "skip-silence-av-desync" && it.severity == "warning" })
        val audioOnlySkipIr = StudioTimelineIr.parseTimelineJson(
            JSONObject()
                .put("container", "m4a")
                .put("clips", JSONArray().put(JSONObject().put("source", "/w/a.mp4")))
                .put("audioEffects", JSONArray().put(JSONObject().put("type", "skip_silence"))),
        )
        assertFalse(audioOnlySkipIr.issues.any { it.rule == "skip-silence-av-desync" })
    }

    @Test
    fun `dynamic PiP rectKeyframes and hardened Smart Trim safety gates work end-to-end`() {
        val pipSpec = JSONObject().put(
            "clips",
            JSONArray().put(
                JSONObject()
                    .put("source", "/w/pip.mp4")
                    .put("durationMs", 4000)
                    .put("fit", "cover")
                    .put("videoFadeInMs", 500)
                    .put("rect", JSONObject().put("x", 0.0).put("y", 0.0).put("w", 0.25).put("h", 0.25))
                    .put(
                        "rectKeyframes",
                        JSONArray()
                            .put(JSONObject().put("timeMs", 0).put("x", 0.0).put("y", 0.0).put("w", 0.25).put("h", 0.25))
                            .put(JSONObject().put("timeMs", 4000).put("x", 0.5).put("y", 0.5).put("w", 0.5).put("h", 0.5).put("rotationDegrees", 15)),
                    ),
            ),
        )
        val pipIr = StudioTimelineIr.parseTimelineJson(pipSpec)
        assertFalse(pipIr.hasBlockingErrors())
        val clip = pipIr.videoClips[0]
        assertEquals("cover", clip.fit)
        assertEquals(0.5f to 0.5f, StudioMedia3Pipeline.computeMaxPipBoxFraction(clip))
        val midState = StudioMedia3Effects.evaluatePipAt(clip, 2000L, 4000L)
        assertEquals(0.375f, midState.w, 1e-4f)
        val (boxW, boxH) = StudioMedia3Pipeline.computePipPresentationBoxPx(clip, 1080, 1920)
        val geo = StudioMedia3Pipeline.computeDynamicPipOverlayGeometry(midState, boxW, boxH, 1080, 1920)
        // scaleX = 0.375 / 0.5 = 0.75 (never double-scaled!)
        assertEquals(0.75f, geo.scaleX, 0.02f)

        // Passthrough MUST reject dynamic PiP / fit != contain
        assertFalse(StudioSmartPlanner.evaluatePassthrough(pipIr, listOf(sampleSdrProbe(20_000L))).canTransmuxVideo)

        // Smart Trim safety gates: allow SDR 8-bit H.264/HEVC + AAC; reject HDR, 10-bit, AV1, and Opus
        val headTrimIr = StudioTimelineIr.TimelineIr(
            container = "mp4",
            videoClips = listOf(StudioTimelineIr.VideoClipIr("c1", "/w/a.mp4", inMs = 2000L, outMs = null, durationMs = null)),
        )
        val sdr20s = sampleSdrProbe(20_000L)
        assertTrue(StudioSmartPlanner.evaluatePassthrough(headTrimIr, listOf(sdr20s)).canSmartTrim)
        assertFalse(StudioSmartPlanner.evaluatePassthrough(headTrimIr, listOf(sampleHdrProbe(20_000L))).canSmartTrim)
        assertFalse(StudioSmartPlanner.evaluatePassthrough(headTrimIr, listOf(sdr20s.copy(bitDepth = 10))).canSmartTrim)
        assertFalse(StudioSmartPlanner.evaluatePassthrough(headTrimIr, listOf(sdr20s.copy(videoMime = "video/av01"))).canSmartTrim)
        assertFalse(StudioSmartPlanner.evaluatePassthrough(headTrimIr, listOf(sdr20s.copy(audioMime = "audio/opus"))).canSmartTrim)
    }
}
