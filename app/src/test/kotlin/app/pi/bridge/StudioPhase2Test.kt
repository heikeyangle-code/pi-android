package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportException
import app.pi.bridge.media.CompositionProjectStore
import app.pi.bridge.media.PiGlEffects
import app.pi.bridge.media.RichTextTypography
import app.pi.bridge.media.StudioEffectsEngine
import app.pi.bridge.media.StudioWorkflowTools
import app.pi.bridge.media.TransitionTimelinePlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Pure-JVM unit test suite covering all Phase 2 Studio workflow upgrades:
 *  - Project Store RFC 7396 Merge Patch, RFC 6902 pointer unescaping, `.pi-doc.json`, and
 *    Media3 1.11.1 `ExportException` structured diagnostics
 *  - Timeline `atMs` absolute placement, `fade_color`, `durationFromMotion`, enriched clip
 *    readback (`srcInMs`/`srcOutMs`/`overlapMs`), and `attachToClip` overlay attachment
 *  - Zero-FBO `RampedRgbMatrixEffect` 4×4 matrix fusion & 8 GPU presets × 8 blend modes + AGSL
 *  - Semantic `quality` ladder (`draft` 540p) + exact `targetSizeMb` bitrate solver
 *  - `beatSync` beat/bar/half_bar/onset snapping in `trim` and `speed` modes
 *  - Pixel `anchor` + `insetPx` NDC math, SMPTE/Reels `safeArea`, CJK kinsoku, auto-shrink,
 *    and traditional vertical CJK layout
 *  - Post-render `analyzeFramePixels` Rec.709 luma & center-black-square artifact detector
 *  - Offline `web_render` HTML escaping & timeline strip bucket timestamps
 */
@OptIn(UnstableApi::class)
class StudioPhase2Test {

    // ----------------------- 1. Project Store & Structured Diagnostics ----

    @Test
    fun `RFC 7396 mergePatchMap recursively merges objects, deletes nulls, and replaces scalars and lists`() {
        val base = mapOf<String, Any?>(
            "output" to mapOf("width" to 1080, "height" to 1920, "quality" to "draft"),
            "colorGrade" to mapOf("exposure" to 0.2, "grain" to 0.15),
            "tags" to listOf("a", "b"),
        )
        val patch = mapOf<String, Any?>(
            "output" to mapOf("quality" to "high", "targetSizeMb" to 25.0),
            "colorGrade" to mapOf("grain" to null),
            "tags" to listOf("c"),
        )
        val merged = CompositionProjectStore.mergePatchMap(base, patch)

        @Suppress("UNCHECKED_CAST")
        val out = merged["output"] as Map<String, Any?>
        assertEquals(1080, out["width"])
        assertEquals(1920, out["height"])
        assertEquals("high", out["quality"])
        assertEquals(25.0, out["targetSizeMb"])

        @Suppress("UNCHECKED_CAST")
        val cg = merged["colorGrade"] as Map<String, Any?>
        assertEquals(0.2, cg["exposure"])
        assertFalse("null patch must delete key", cg.containsKey("grain"))
        assertEquals(listOf("c"), merged["tags"])

        // Original map remains untouched (immutability)
        @Suppress("UNCHECKED_CAST")
        assertEquals("draft", (base["output"] as Map<String, Any?>)["quality"])
    }

    @Test
    fun `RFC 6902 unescapeJsonPointer decodes ~1 before ~0 cleanly`() {
        assertEquals("a/b", CompositionProjectStore.unescapeJsonPointer("a~1b"))
        assertEquals("m~n", CompositionProjectStore.unescapeJsonPointer("m~0n"))
        assertEquals("~1", CompositionProjectStore.unescapeJsonPointer("~01"))
        assertTrue(CompositionProjectStore.isPiDocProjectFile("/work/doc.pi-doc.json"))
        assertTrue(CompositionProjectStore.isPiDocProjectFile("FILM.PI-DOC.JSON"))
        assertFalse(CompositionProjectStore.isPiDocProjectFile("film.json"))
    }

    @Test
    fun `classifyExportErrorCode maps official Media3 ExportException error codes to stages and retryability`() {
        val ioNotFound = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertEquals("io", ioNotFound.stage)
        assertFalse(ioNotFound.retryable)
        assertNotNull(ioNotFound.hint)

        val ioTimeout = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        assertEquals("io", ioTimeout.stage)
        assertTrue(ioTimeout.retryable)

        val decoder = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_DECODING_FAILED)
        assertEquals("decoder", decoder.stage)
        assertTrue(decoder.hint!!.contains("prepareAssets"))

        val encoder = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED)
        assertEquals("encoder", encoder.stage)

        val effect = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        assertEquals("effect", effect.stage)

        val audio = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_AUDIO_PROCESSING_FAILED)
        assertEquals("audio", audio.stage)

        val muxTimeout = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_MUXING_TIMEOUT)
        assertEquals("muxer", muxTimeout.stage)
        assertTrue("MUXING_TIMEOUT must be marked retryable", muxTimeout.retryable)

        val runtime = CompositionProjectStore.classifyExportErrorCode(ExportException.ERROR_CODE_FAILED_RUNTIME_CHECK)
        assertEquals("runtime", runtime.stage)
    }

    @Test
    fun `classifyThrowable extracts clipIndex, trackIndex, and param from validation errors`() {
        val err = DeviceActionException(
            DeviceDenial(
                code = DeviceDenial.BAD_REQUEST,
                reason = "clips[4].speedSegments 超出范围",
                hint = "检查时间戳",
                stage = "validation",
            ),
        )
        val diag = CompositionProjectStore.classifyThrowable(err)
        assertEquals("validation", diag.stage)
        assertEquals(4, diag.clipIndex)
        assertEquals("speedSegments", diag.param)
        assertEquals("检查时间戳", diag.hint)
    }

    // ------------------------ 2. Timeline atMs, fade_color & attachToClip ----

    @Test
    fun `TransitionTimelinePlanner atMs inserts gaps forward and auto-trims overlapping previous clip`() {
        val plan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(index = 0, durationMs = 4000L, gapMs = 0L, incomingTransition = null, srcInMs = 500L),
                // Explicit atMs=3000ms overlaps clip 0 (ends at 4000ms) -> auto-trims clip 0 to 3000ms!
                TransitionTimelinePlanner.ClipTimingInput(index = 1, durationMs = 2000L, gapMs = 0L, incomingTransition = null, atMs = 3000L),
                // Explicit atMs=6500ms leaves a 1500ms gap after clip 1 (ends at 5000ms)
                TransitionTimelinePlanner.ClipTimingInput(index = 2, durationMs = 2500L, gapMs = 0L, incomingTransition = null, atMs = 6500L),
            ),
        )
        assertEquals(0L, plan.slots[0].timelineStartMs)
        assertEquals(3000L, plan.slots[0].timelineEndMs)
        assertEquals(3000L, plan.slots[0].trimmedDurationMs)
        assertEquals(500L, plan.slots[0].srcInMs)
        assertEquals(3500L, plan.slots[0].srcOutMs)

        assertEquals(3000L, plan.slots[1].timelineStartMs)
        assertEquals(5000L, plan.slots[1].timelineEndMs)

        assertEquals(6500L, plan.slots[2].timelineStartMs)
        assertEquals(9000L, plan.slots[2].timelineEndMs)
        assertEquals(1500L, plan.slots[2].leadingGapMs)
        assertEquals(9000L, plan.totalDurationMs)
        assertTrue(plan.warnings.any { it.contains("atMs=3000ms") })
    }

    @Test
    fun `TransitionTimelinePlanner schedules fade_color shader with custom RGB and durationFromMotion`() {
        val warmColor = floatArrayOf(0.95f, 0.88f, 0.76f)
        val slowPlan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(index = 0, durationMs = 5000L, gapMs = 0L, incomingTransition = null, motionVelocity = 0.0f),
                TransitionTimelinePlanner.ClipTimingInput(
                    index = 1,
                    durationMs = 5000L,
                    gapMs = 0L,
                    incomingTransition = TransitionTimelinePlanner.TransitionSpec(
                        type = TransitionTimelinePlanner.TransitionType.FADE_COLOR,
                        durationMs = 600L,
                        fadeColor = warmColor,
                        durationFromMotion = true,
                    ),
                    motionVelocity = 0.0f,
                ),
            ),
        )
        val fastPlan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(index = 0, durationMs = 5000L, gapMs = 0L, incomingTransition = null, motionVelocity = 0.9f),
                TransitionTimelinePlanner.ClipTimingInput(
                    index = 1,
                    durationMs = 5000L,
                    gapMs = 0L,
                    incomingTransition = TransitionTimelinePlanner.TransitionSpec(
                        type = TransitionTimelinePlanner.TransitionType.FADE_COLOR,
                        durationMs = 600L,
                        fadeColor = warmColor,
                        durationFromMotion = true,
                    ),
                    motionVelocity = 0.9f,
                ),
            ),
        )
        assertTrue("Still clips should get longer adaptive dissolve than fast motion", slowPlan.windows[0].durationMs > fastPlan.windows[0].durationMs)
        assertEquals(slowPlan.windows[0].durationMs, slowPlan.slots[1].overlapMs)
        val att = slowPlan.slots[0].shaderAttachments.firstOrNull()
        assertNotNull(att)
        assertEquals(PiGlEffects.TransitionShaderKind.FADE_COLOR, att!!.kind)
        val fc = att!!.fadeColor!!
        assertEquals(0.95f, fc[0], 1e-4f)
        assertEquals(0.88f, fc[1], 1e-4f)
        assertEquals(0.76f, fc[2], 1e-4f)
    }

    @Test
    fun `resolveAttachedOverlayWindow anchors cleanly to clip start and end even after transition overlap`() {
        val plan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(index = 0, durationMs = 4000L, gapMs = 0L, incomingTransition = null),
                TransitionTimelinePlanner.ClipTimingInput(
                    index = 1,
                    durationMs = 4000L,
                    gapMs = 0L,
                    incomingTransition = TransitionTimelinePlanner.TransitionSpec(
                        type = TransitionTimelinePlanner.TransitionType.CROSSFADE,
                        durationMs = 800L,
                    ),
                ),
            ),
        )
        // Clip 1 starts at 3200ms and ends at 7200ms due to 800ms overlap.
        assertEquals(3200L, plan.slots[1].timelineStartMs)
        assertEquals(7200L, plan.slots[1].timelineEndMs)

        // Attach to clip 1 start + 600ms offset for 2000ms duration
        val (s1, e1) = TransitionTimelinePlanner.resolveAttachedOverlayWindow(
            attachToClip = 1,
            offsetMs = 600L,
            durationMs = 2000L,
            anchorTo = "start",
            slots = plan.slots,
        )
        assertEquals(3800L, s1)
        assertEquals(5800L, e1)

        // Attach to clip 1 end - 200ms offset for 1500ms duration
        val (s2, e2) = TransitionTimelinePlanner.resolveAttachedOverlayWindow(
            attachToClip = 1,
            offsetMs = -200L,
            durationMs = 1500L,
            anchorTo = "end",
            slots = plan.slots,
        )
        assertEquals(5500L, s2)
        assertEquals(7000L, e2)
    }

    // --------------------- 3. Ramped RgbMatrix & Cinema GPU Presets ----

    @Test
    fun `RampedRgbMatrixEffect fuses exposure, brightness, saturation, and custom color fade accurately`() {
        val cfg = StudioEffectsEngine.ClipColorRampConfig(
            exposure = StudioEffectsEngine.ScalarRamp(from = 0f, to = 1f, startMs = 0L, endMs = 1000L, curve = "linear"),
            brightness = StudioEffectsEngine.ScalarRamp(from = 0f, to = 0.25f, startMs = 0L, endMs = 1000L, curve = "linear"),
            fade = StudioEffectsEngine.ClipFadeSpec(
                fadeInMs = 500L,
                fadeOutMs = 0L,
                colorR = 1.0f,
                colorG = 0.5f,
                colorB = 0.25f,
                curve = "linear",
            ),
        )
        // At t=0ms: fade visibility p=0 -> output must be solid fadeColor (1.0, 0.5, 0.25) regardless of input!
        val m0 = StudioEffectsEngine.computeColorRampMatrix(cfg, localMs = 0.0, clipDurationMs = 1000L)
        assertEquals(0f, m0[0], 1e-4f)
        assertEquals(1.0f, m0[12], 1e-4f)
        assertEquals(0.5f, m0[13], 1e-4f)
        assertEquals(0.25f, m0[14], 1e-4f)

        // At t=1000ms: fade visibility p=1, exposure=+1EV (2x scale), brightness=+0.25 offset
        val mEnd = StudioEffectsEngine.computeColorRampMatrix(cfg, localMs = 1000.0, clipDurationMs = 1000L)
        assertEquals(2.0f, mEnd[0], 1e-4f)
        assertEquals(2.0f, mEnd[5], 1e-4f)
        assertEquals(2.0f, mEnd[10], 1e-4f)
        assertEquals(0.25f, mEnd[12], 1e-4f)
        assertEquals(0.25f, mEnd[13], 1e-4f)
        assertEquals(0.25f, mEnd[14], 1e-4f)

        // RampedRgbMatrixEffect shifts global PTS by clipTimelineStartUs
        val effect = StudioEffectsEngine.RampedRgbMatrixEffect(cfg, clipTimelineStartUs = 2_000_000L, clipDurationMs = 1000L)
        val mAt2s = effect.getMatrix(2_000_000L, useHdr = false)
        assertEquals(1.0f, mAt2s[12], 1e-4f)
    }

    @Test
    fun `all 8 shader presets and 8 blend modes parse and emit valid AGSL`() {
        val presets = listOf("grain", "light_leak", "vignette", "bokeh", "film_halation", "bloom", "chromatic_aberration", "duotone")
        val blends = listOf("normal", "screen", "multiply", "overlay", "add", "soft_light", "lighten", "darken")

        for (b in blends) {
            val parsed = StudioEffectsEngine.parseBlendMode(b)
            assertEquals(b, parsed.wire)
        }
        for (p in presets) {
            val preset = StudioEffectsEngine.parsePresetName(p, "preset")
            assertEquals(p, preset.wire)
            val cfg = StudioEffectsEngine.ShaderPresetConfig(preset = preset)
            val agslStandalone = StudioEffectsEngine.buildStandaloneAgslForPreset(cfg, hasInputImage = false)
            assertTrue("AGSL for $p must declare main", agslStandalone.contains("half4 main(float2 fragCoord)"))
            val agslInput = StudioEffectsEngine.buildStandaloneAgslForPreset(cfg, hasInputImage = true)
            assertTrue("AGSL with input for $p must declare uInput", agslInput.contains("uniform shader uInput;"))
        }
    }

    // ------------------- 4. Quality Ladder & Beat-Sync Cut Alignment ----

    @Test
    fun `resolveOutputQualitySpec draft downscales to 540p 24fps and targetSizeMb solves exact bitrate`() {
        val draft = StudioWorkflowTools.resolveOutputQualitySpec(
            rawQuality = "draft",
            targetSizeMb = null,
            explicitBitrate = 0,
            explicitAudioBitrate = 0,
            baseWidth = 1080,
            baseHeight = 1920,
            explicitFps = null,
            estimatedDurationMs = 60_000L,
        )
        assertTrue(draft.isDraft)
        assertEquals(540, draft.width)
        assertEquals(960, draft.height)
        assertEquals(24f, draft.fps, 1e-3f)
        assertEquals(0, draft.maxBFrames)

        // Never upscales smaller inputs
        val smallDraft = StudioWorkflowTools.resolveOutputQualitySpec("draft", null, 0, 0, 480, 640, null, 10_000L)
        assertEquals(480, smallDraft.width)
        assertEquals(640, smallDraft.height)

        // Monotonic bitrate ladder for 1080x1920@30fps
        val tiers = listOf("draft", "low", "medium", "high", "master").map { t ->
            StudioWorkflowTools.resolveOutputQualitySpec(t, null, 0, 0, 1080, 1920, 30f, 30_000L).targetVideoBitrate
        }
        for (i in 0 until tiers.lastIndex) {
            assertTrue("Expected bitrate ${tiers[i]} < ${tiers[i + 1]}", tiers[i] < tiers[i + 1])
        }

        // targetSizeMb: 10 MiB over 10s with 192kbps audio -> ~7.86 Mbps video
        val sized = StudioWorkflowTools.resolveOutputQualitySpec(
            rawQuality = "medium",
            targetSizeMb = 10.0,
            explicitBitrate = 0,
            explicitAudioBitrate = 192_000,
            baseWidth = 1080,
            baseHeight = 1920,
            explicitFps = 30f,
            estimatedDurationMs = 10_000L,
        )
        val expectedVideoBps = ((10.0 * 1_048_576.0 * 8.0 * 0.96) / 10.0 - 192_000.0).toInt()
        assertTrue(abs(sized.targetVideoBitrate - expectedVideoBps) <= 10)
    }

    @Test
    fun `planBeatSnaps aligns clip boundaries to beats and bars in trim and speed modes`() {
        // 120 BPM => beats every 500ms: 0, 500, 1000, 1500, 2000, 2500, 3000, 3500, 4000, ...
        val beats = (0..20).map { it * 500L }
        val clips = listOf(
            StudioWorkflowTools.BeatSyncClipInput(0, durationMs = 1850L, gapMs = 0L, incomingOverlapMs = 0L, currentSpeed = 1f, maxAvailableDurationMs = 5000L, isImage = false),
            StudioWorkflowTools.BeatSyncClipInput(1, durationMs = 2120L, gapMs = 0L, incomingOverlapMs = 0L, currentSpeed = 1f, maxAvailableDurationMs = 5000L, isImage = false),
            StudioWorkflowTools.BeatSyncClipInput(2, durationMs = 3000L, gapMs = 0L, incomingOverlapMs = 0L, currentSpeed = 1f, maxAvailableDurationMs = 5000L, isImage = false),
        )
        // Trim mode on "bar" (beats every 2000ms: 0, 2000, 4000, 6000)
        val trimRes = StudioWorkflowTools.planBeatSnaps(
            clips = clips,
            beatsMs = beats,
            onsetsMs = emptyList(),
            cutOn = "bar",
            beatsPerBar = 4,
            maxShiftMs = 300L,
            mode = "trim",
        )
        assertEquals(2, trimRes.adjustments.size)
        // Clip 0 (1850ms) snaps to 2000ms (+150ms)
        assertEquals(2000L, trimRes.adjustments[0].snappedEndMs)
        assertEquals(2000L, trimRes.adjustments[0].newDurationMs)
        assertEquals("trim", trimRes.adjustments[0].appliedMode)
        // Clip 1 (starts at 2000, origEnd=4120ms) snaps to 4000ms (-120ms)
        assertEquals(4000L, trimRes.adjustments[1].snappedEndMs)
        assertEquals(2000L, trimRes.adjustments[1].newDurationMs)

        // Speed mode adjusts playback speed rather than trimming content
        val speedRes = StudioWorkflowTools.planBeatSnaps(
            clips = clips,
            beatsMs = beats,
            onsetsMs = emptyList(),
            cutOn = "bar",
            beatsPerBar = 4,
            maxShiftMs = 300L,
            mode = "speed",
        )
        assertEquals(2, speedRes.adjustments.size)
        assertEquals("speed", speedRes.adjustments[0].appliedMode)
        assertEquals(1850f / 2000f, speedRes.adjustments[0].newSpeed, 1e-3f)
    }

    // --------------------- 5. Rich Typography & Safe Area ----

    @Test
    fun `computeAnchorNdcPlacement maps pixel anchors and safeArea to exact Media3 +y-up NDC`() {
        val reelsSafe = RichTextTypography.resolveSafeAreaMargins("reels", 1080, 1920)
        assertNotNull(reelsSafe)
        assertEquals("reels", reelsSafe!!.profile)
        assertNull(RichTextTypography.resolveSafeAreaMargins("none", 1080, 1920))

        // Top-left with 54px X / 96px Y inset on 1080x1920 -> bgX = -1 + 2*54/1080 = -0.9, bgY = +1 - 2*96/1920 = +0.9
        val tl = RichTextTypography.computeAnchorNdcPlacement("top-left", 54f, 96f, 1080, 1920, safeArea = null)
        assertEquals(-0.9f, tl.bgX, 1e-4f)
        assertEquals(0.9f, tl.bgY, 1e-4f)
        assertEquals(-1f, tl.ovX, 1e-4f)
        assertEquals(1f, tl.ovY, 1e-4f)

        // Bottom-right with tiny 10px inset clamped by Reels safe area (right=14%, bottom=22%)
        val br = RichTextTypography.computeAnchorNdcPlacement("bottom-right", 10f, 10f, 1080, 1920, safeArea = reelsSafe)
        assertTrue("Reels right safe margin must push bgX <= 0.73", br.bgX <= 0.73f)
        assertTrue("Reels bottom safe margin must push bgY >= -0.57", br.bgY >= -0.57f)
        assertEquals(1f, br.ovX, 1e-4f)
        assertEquals(-1f, br.ovY, 1e-4f)
    }

    @Test
    fun `CJK kinsoku, font auto-shrink, and vertical glyph mapping obey publishing typography rules`() {
        // Closing punctuation at line 2 start is pulled up to line 1 end; dangling opening bracket is pushed down
        val fixed1 = RichTextTypography.enforceKinsokuOnLines(listOf("山川湖海", "，皆是归途"))
        assertEquals(listOf("山川湖海，", "皆是归途"), fixed1)

        val fixed2 = RichTextTypography.enforceKinsokuOnLines(listOf("他说「", "明月何时照我还」"))
        assertEquals(listOf("他说", "「明月何时照我还」"), fixed2)

        // Auto-shrink steps font size down until lineCount <= maxLines
        val chosen = RichTextTypography.chooseReadableFontSize(requestedSizePx = 48f, maxLines = 2) { sz ->
            if (sz > 38f) 3 else 2
        }
        assertEquals(38f, chosen, 1e-3f)

        // Vertical CJK presentation forms & column splitting
        assertEquals('﹁', RichTextTypography.mapToVerticalGlyph('「'))
        assertEquals('﹂', RichTextTypography.mapToVerticalGlyph('」'))
        assertEquals('︱', RichTextTypography.mapToVerticalGlyph('—'))
        assertEquals('︙', RichTextTypography.mapToVerticalGlyph('…'))
        val cols = RichTextTypography.splitVerticalColumns("春眠不觉晓，处处闻啼鸟", maxCharsPerCol = 5)
        assertFalse("Column 2 must not start with orphan comma", cols[1].startsWith("，"))
    }

    // ---------------- 6. Frame Verification & Offline Templates ----

    @Test
    fun `analyzeFramePixels computes standard Rec709 luma, RMS contrast, shadow and highlight clipping, and black or white frame flags`() {
        val w = 64
        val h = 64
        val midGray = (0xFF shl 24) or (128 shl 16) or (128 shl 8) or 128
        val pureBlack = 0xFF000000.toInt()
        val pureWhite = 0xFFFFFFFF.toInt()

        // Uniform mid-gray frame: zero contrast, zero clipping
        val midMetrics = StudioWorkflowTools.analyzeFramePixels(IntArray(w * h) { midGray }, w, h)
        assertFalse(midMetrics.isNearBlack)
        assertFalse(midMetrics.isNearWhite)
        assertEquals(128.0, midMetrics.meanLuma, 0.5)
        assertEquals(0.0, midMetrics.lumaStdDev, 0.1)
        assertEquals(0.0, midMetrics.clippedLowPct, 0.1)
        assertEquals(0.0, midMetrics.clippedHighPct, 0.1)

        // Solid black fade frame
        val blackMetrics = StudioWorkflowTools.analyzeFramePixels(IntArray(w * h) { pureBlack }, w, h)
        assertTrue(blackMetrics.isNearBlack)
        assertFalse(blackMetrics.isNearWhite)
        assertEquals(100.0, blackMetrics.clippedLowPct, 0.1)
        assertEquals(0.0, blackMetrics.clippedHighPct, 0.1)

        // Solid white flash frame
        val whiteMetrics = StudioWorkflowTools.analyzeFramePixels(IntArray(w * h) { pureWhite }, w, h)
        assertFalse(whiteMetrics.isNearBlack)
        assertTrue(whiteMetrics.isNearWhite)
        assertEquals(0.0, whiteMetrics.clippedLowPct, 0.1)
        assertEquals(100.0, whiteMetrics.clippedHighPct, 0.1)

        // Half-black / half-white high-contrast frame (must NOT be flagged as black or white)
        val split = IntArray(w * h) { idx -> if (idx / w < h / 2) pureBlack else pureWhite }
        val splitMetrics = StudioWorkflowTools.analyzeFramePixels(split, w, h)
        assertFalse(splitMetrics.isNearBlack)
        assertFalse(splitMetrics.isNearWhite)
        assertEquals(127.5, splitMetrics.meanLuma, 1.0)
        assertTrue("High-contrast frame must have large lumaStdDev", splitMetrics.lumaStdDev > 120.0)
        assertEquals(50.0, splitMetrics.clippedLowPct, 1.5)
        assertEquals(50.0, splitMetrics.clippedHighPct, 1.5)

        // Uniform timeline strip timestamps stay strictly within [0, durationMs)
        val times = StudioWorkflowTools.uniformTimestamps(10_000L, 5)
        assertEquals(listOf(1000L, 3000L, 5000L, 7000L, 9000L), times)
    }

    @Test
    fun `escapeHtml sanitizes XSS metacharacters and converts newlines to br`() {
        val escaped = StudioWorkflowTools.escapeHtml("<script>alert(\"A & B\")</script>\nLine 2 'ok'")
        assertEquals("&lt;script&gt;alert(&quot;A &amp; B&quot;)&lt;/script&gt;<br/>Line 2 &#39;ok&#39;", escaped)
    }

    // ---------------- 7. Deep Audit Regression Locks ----

    @Test
    fun `AGSL presets sample in canvas uResolution space, implement real CA and bloom halo, and use preset-specific default colors`() {
        // String shorthand defaults must give black vignette & navy/gold duotone (never light_leak orange)
        val vigCfg = StudioEffectsEngine.ShaderPresetConfig(preset = StudioEffectsEngine.ShaderPreset.VIGNETTE)
        assertEquals(0f, vigCfg.colorA[0], 1e-4f)
        assertEquals(0f, vigCfg.colorA[1], 1e-4f)
        assertEquals(0f, vigCfg.colorA[2], 1e-4f)
        assertEquals(StudioEffectsEngine.BlendModeType.MULTIPLY, vigCfg.blendMode)

        val duoCfg = StudioEffectsEngine.ShaderPresetConfig(preset = StudioEffectsEngine.ShaderPreset.DUOTONE)
        assertTrue(duoCfg.colorA[0] < 0.15f && duoCfg.colorB[0] > 0.90f)

        // All 8 AGSL presets with inputImage must sample via uResolution (matching BitmapShader localMatrix), never * uInputSize
        for (preset in StudioEffectsEngine.ShaderPreset.entries) {
            val agsl = StudioEffectsEngine.buildStandaloneAgslForPreset(
                StudioEffectsEngine.ShaderPresetConfig(preset = preset),
                hasInputImage = true,
            )
            assertFalse("AGSL for ${preset.wire} must not multiply uv by uInputSize", agsl.contains("* uInputSize"))
            assertTrue("AGSL for ${preset.wire} must sample uInput in uResolution space", agsl.contains("* uResolution"))
        }

        // Chromatic aberration AGSL must perform real radial R/B offset sampling
        val caAgsl = StudioEffectsEngine.buildStandaloneAgslForPreset(
            StudioEffectsEngine.ShaderPresetConfig(preset = StudioEffectsEngine.ShaderPreset.CHROMATIC_ABERRATION),
            hasInputImage = true,
        )
        assertTrue("CA AGSL must offset R channel", caAgsl.contains("sampleBase(uv + caDir).r"))
        assertTrue("CA AGSL must offset B channel", caAgsl.contains("sampleBase(uv - caDir).b"))

        // Bloom & Halation AGSL must perform multi-tap radial halo sampling
        for (p in listOf(StudioEffectsEngine.ShaderPreset.BLOOM, StudioEffectsEngine.ShaderPreset.FILM_HALATION)) {
            val haloAgsl = StudioEffectsEngine.buildStandaloneAgslForPreset(
                StudioEffectsEngine.ShaderPresetConfig(preset = p),
                hasInputImage = true,
            )
            assertTrue("${p.wire} AGSL must compute multi-tap radial halo", haloAgsl.contains("float3 halo = float3(0.0);"))
        }

        // Vignette & Bokeh AGSL must use monotonically increasing smoothstep edges (never inverted high->low)
        val vigAgsl = StudioEffectsEngine.buildStandaloneAgslForPreset(vigCfg, hasInputImage = true)
        assertTrue("Vignette AGSL must use 1.0 - smoothstep(low, high, d)", vigAgsl.contains("1.0 - smoothstep(0.32"))
        val bokehAgsl = StudioEffectsEngine.buildStandaloneAgslForPreset(
            StudioEffectsEngine.ShaderPresetConfig(preset = StudioEffectsEngine.ShaderPreset.BOKEH),
            hasInputImage = true,
        )
        assertTrue("Bokeh AGSL must use 1.0 - smoothstep(rad * 0.58, rad, dist)", bokehAgsl.contains("1.0 - smoothstep(rad * 0.58, rad, dist)"))
    }

    @Test
    fun `VideoComposeEngine parses ambienceDuck booleans and numbers, exportAudio file paths, and default verifyFrames timestamps`() {
        assertEquals("pi-prepared-assets", StudioWorkflowTools.PREPARED_CACHE_DIR)

        // ambienceDuck: true / numeric / false
        val duckDefault = VideoComposeEngine.parseAmbienceDuckRaw(true)
        assertNotNull(duckDefault)
        assertEquals(-18.0, duckDefault!!.db, 1e-4)
        assertEquals(0, duckDefault.onTrackIndex)

        val duckNum = VideoComposeEngine.parseAmbienceDuckRaw(-24)
        assertNotNull(duckNum)
        assertEquals(-24.0, duckNum!!.db, 1e-4)
        assertNull(VideoComposeEngine.parseAmbienceDuckRaw(false))

        // exportAudio: string path vs bare format vs boolean
        assertEquals("m4a" to "master.m4a", VideoComposeEngine.resolveExportAudioFormatAndPath("master.m4a", null))
        assertEquals("wav" to "/sdcard/Movies/mix.wav", VideoComposeEngine.resolveExportAudioFormatAndPath("/sdcard/Movies/mix.wav", null))
        assertEquals("wav" to null, VideoComposeEngine.resolveExportAudioFormatAndPath("wav", null))
        assertEquals("ogg" to "/sdcard/stem.ogg", VideoComposeEngine.resolveExportAudioFormatAndPath(true, "/sdcard/stem.ogg"))
        assertEquals("m4a" to null, VideoComposeEngine.resolveExportAudioFormatAndPath(true, null))

        // verifyFrames auto-derived timestamps cover transition midpoints + uniform spread
        val plan = TransitionTimelinePlanner.plan(
            listOf(
                TransitionTimelinePlanner.ClipTimingInput(0, 4000L, 0L, null),
                TransitionTimelinePlanner.ClipTimingInput(
                    1,
                    4000L,
                    0L,
                    TransitionTimelinePlanner.TransitionSpec(TransitionTimelinePlanner.TransitionType.CROSSFADE, 1000L),
                ),
            ),
        )
        // Transition window is [3000ms, 4000ms] -> midpoint 3500ms; total duration 7000ms
        val autoTimes = VideoComposeEngine.deriveDefaultVerifyTimestamps(plan, plan.totalDurationMs)
        assertTrue("Auto verify timestamps must include transition midpoint 3500ms: $autoTimes", autoTimes.contains(3500L))
        assertTrue(autoTimes.size in 5..12)
        assertEquals(autoTimes.sorted(), autoTimes)
    }
}
