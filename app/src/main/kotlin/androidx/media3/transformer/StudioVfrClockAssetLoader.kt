package androidx.media3.transformer

import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.annotation.ColorInt
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.TimestampIterator
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableMap
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-decode VFR clock [AssetLoader] for the unified Chromium + WebCodecs pipeline.
 *
 * Lives in `package androidx.media3.transformer` because [AssetLoader.CompositionSettings]
 * is package-private in Media3 1.11.1.
 *
 * Instead of opening a redundant Media3 hardware video decoder just to drive native VFR frame
 * timestamps, this loader feeds a single lightweight 16x16 solid [Bitmap] into Media3's
 * [SampleConsumer.queueInputBitmap] with an exact [ArrayTimestampIterator] over the pre-scanned
 * source PTS table. This guarantees:
 * 1. Zero double-decode (works at full speed even for 4K 60fps/120fps footage).
 * 2. Zero timestamp offset drift (Media3 output frames and WebView/Tile Atlas read the exact same
 *    `LongArray` of microsecond timestamps).
 */
@OptIn(UnstableApi::class)
@UnstableApi
class StudioVfrClockAssetLoader private constructor(
    private val clockId: String?,
    private val spec: ClockSpec,
    private val listener: AssetLoader.Listener,
) : AssetLoader {

    class ClockSpec(
        val timestampsUs: LongArray,
        val durationUs: Long,
        @ColorInt val colorArgb: Int,
        val frameRate: Float = Format.NO_VALUE.toFloat(),
    )

    class ArrayTimestampIterator(
        private val timestampsUs: LongArray,
    ) : TimestampIterator {
        private var index = 0

        override fun hasNext(): Boolean = index < timestampsUs.size

        override fun next(): Long {
            check(hasNext()) { "ArrayTimestampIterator exhausted (size=${timestampsUs.size})" }
            return timestampsUs[index++]
        }

        override fun copyOf(): TimestampIterator = ArrayTimestampIterator(timestampsUs)

        override fun getLastTimestampUs(): Long {
            return if (timestampsUs.isEmpty()) C.TIME_UNSET else timestampsUs[timestampsUs.lastIndex]
        }
    }

    private val scheduledExecutorService: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "PiStudioVfrClock").apply { isDaemon = true }
        }
    private val released = AtomicBoolean(false)

    @Volatile
    private var sampleConsumer: SampleConsumer? = null

    @Volatile
    private var progressState: Int = Transformer.PROGRESS_STATE_NOT_STARTED

    @Volatile
    private var progress: Int = 0

    override fun start() {
        progressState = Transformer.PROGRESS_STATE_AVAILABLE
        listener.onDurationUs(spec.durationUs)
        listener.onTrackCount(1)
        scheduledExecutorService.submit {
            if (released.get()) return@submit
            try {
                val bitmap = Bitmap.createBitmap(CLOCK_BITMAP_SIZE, CLOCK_BITMAP_SIZE, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(spec.colorArgb)
                val fmtBuilder = Format.Builder()
                    .setWidth(bitmap.width)
                    .setHeight(bitmap.height)
                    .setSampleMimeType(MimeTypes.IMAGE_RAW)
                    .setColorInfo(ColorInfo.SRGB_BT709_FULL)
                if (spec.frameRate.isFinite() && spec.frameRate > 0f) {
                    fmtBuilder.setFrameRate(spec.frameRate)
                }
                val inputFormat = fmtBuilder.build()
                progress = 50
                listener.onTrackAdded(inputFormat, AssetLoader.SUPPORTED_OUTPUT_TYPE_DECODED)
                scheduledExecutorService.submit { queueBitmapInternal(bitmap, inputFormat) }
            } catch (e: RuntimeException) {
                listener.onError(ExportException.createForAssetLoader(e, ExportException.ERROR_CODE_UNSPECIFIED))
            }
        }
    }

    private fun queueBitmapInternal(bitmap: Bitmap, format: Format) {
        if (released.get()) return
        try {
            val existingConsumer = sampleConsumer
            if (existingConsumer == null) {
                sampleConsumer = listener.onOutputFormat(format)
                scheduledExecutorService.schedule(
                    { queueBitmapInternal(bitmap, format) },
                    QUEUE_BITMAP_INTERVAL_MS,
                    TimeUnit.MILLISECONDS,
                )
                return
            }
            when (existingConsumer.queueInputBitmap(bitmap, ArrayTimestampIterator(spec.timestampsUs))) {
                SampleConsumer.INPUT_RESULT_SUCCESS -> {
                    progress = 100
                    existingConsumer.signalEndOfVideoInput()
                }
                SampleConsumer.INPUT_RESULT_TRY_AGAIN_LATER -> {
                    scheduledExecutorService.schedule(
                        { queueBitmapInternal(bitmap, format) },
                        QUEUE_BITMAP_INTERVAL_MS,
                        TimeUnit.MILLISECONDS,
                    )
                }
                SampleConsumer.INPUT_RESULT_END_OF_STREAM -> {
                    progress = 100
                }
                else -> throw IllegalStateException("Unexpected SampleConsumer.queueInputBitmap result")
            }
        } catch (e: ExportException) {
            listener.onError(e)
        } catch (e: RuntimeException) {
            listener.onError(ExportException.createForAssetLoader(e, ExportException.ERROR_CODE_UNSPECIFIED))
        }
    }

    override fun getProgress(progressHolder: ProgressHolder): Int {
        if (progressState == Transformer.PROGRESS_STATE_AVAILABLE) {
            progressHolder.progress = progress
        }
        return progressState
    }

    override fun getDecoderNames(): ImmutableMap<Int, String> = ImmutableMap.of()

    override fun release() {
        released.set(true)
        progressState = Transformer.PROGRESS_STATE_NOT_STARTED
        unregisterClockById(clockId)
        scheduledExecutorService.shutdownNow()
    }

    companion object {
        const val URI_SCHEME = "pi-vfr-clock"
        private const val CLOCK_BITMAP_SIZE = 16
        private const val QUEUE_BITMAP_INTERVAL_MS = 10L
        private const val MAX_REGISTERED_CLOCKS = 16

        private val registryLock = Any()
        private val registry = LinkedHashMap<String, ClockSpec>(MAX_REGISTERED_CLOCKS, 0.75f, false)

        fun registerClockId(
            timestampsUs: LongArray,
            durationUs: Long,
            @ColorInt colorArgb: Int,
            frameRate: Float = Format.NO_VALUE.toFloat(),
        ): String {
            require(timestampsUs.isNotEmpty()) { "timestampsUs must not be empty" }
            val safeDurationUs = maxOf(durationUs, timestampsUs.last() + 1L, 1_000L)
            val id = UUID.randomUUID().toString()
            val spec = ClockSpec(
                timestampsUs = timestampsUs,
                durationUs = safeDurationUs,
                colorArgb = colorArgb,
                frameRate = frameRate,
            )
            synchronized(registryLock) {
                while (registry.size >= MAX_REGISTERED_CLOCKS) {
                    val oldestKey = registry.keys.firstOrNull() ?: break
                    registry.remove(oldestKey)
                }
                registry[id] = spec
            }
            return id
        }

        fun registerClock(
            timestampsUs: LongArray,
            durationUs: Long,
            @ColorInt colorArgb: Int,
            frameRate: Float = Format.NO_VALUE.toFloat(),
        ): Uri = Uri.parse("$URI_SCHEME://${registerClockId(timestampsUs, durationUs, colorArgb, frameRate)}")

        fun resolveClockById(id: String?): ClockSpec? {
            if (id.isNullOrEmpty()) return null
            return synchronized(registryLock) { registry[id] }
        }

        fun resolveClock(uri: Uri?): ClockSpec? {
            if (uri == null || uri.scheme != URI_SCHEME) return null
            val id = uri.host?.takeIf { it.isNotEmpty() }
                ?: uri.schemeSpecificPart?.removePrefix("//")?.takeIf { it.isNotEmpty() }
                ?: return null
            return resolveClockById(id)
        }

        fun unregisterClockById(id: String?) {
            if (id.isNullOrEmpty()) return
            synchronized(registryLock) { registry.remove(id) }
        }

        fun unregisterClock(uri: Uri?) {
            if (uri == null || uri.scheme != URI_SCHEME) return
            val id = uri.host?.takeIf { it.isNotEmpty() }
                ?: uri.schemeSpecificPart?.removePrefix("//")?.takeIf { it.isNotEmpty() }
                ?: return
            unregisterClockById(id)
        }

        internal fun extractClockId(uri: Uri?): String? {
            if (uri == null || uri.scheme != URI_SCHEME) return null
            return uri.host?.takeIf { it.isNotEmpty() }
                ?: uri.schemeSpecificPart?.removePrefix("//")?.takeIf { it.isNotEmpty() }
        }

        internal fun create(clockId: String?, spec: ClockSpec, listener: AssetLoader.Listener): StudioVfrClockAssetLoader {
            return StudioVfrClockAssetLoader(clockId, spec, listener)
        }
    }
}

/**
 * Delegating [AssetLoader.Factory] that intercepts `pi-vfr-clock://` items and routes all other
 * media items to [delegate] (typically [DefaultAssetLoaderFactory]).
 */
@OptIn(UnstableApi::class)
@UnstableApi
class StudioVfrClockAssetLoaderFactory(
    private val delegate: AssetLoader.Factory,
) : AssetLoader.Factory {
    override fun createAssetLoader(
        editedMediaItem: EditedMediaItem,
        looper: Looper,
        listener: AssetLoader.Listener,
        compositionSettings: AssetLoader.CompositionSettings,
    ): AssetLoader {
        val uri = editedMediaItem.mediaItem.localConfiguration?.uri
        val clockId = StudioVfrClockAssetLoader.extractClockId(uri)
        val spec = StudioVfrClockAssetLoader.resolveClockById(clockId)
        if (spec != null) {
            return StudioVfrClockAssetLoader.create(clockId, spec, listener)
        }
        return delegate.createAssetLoader(editedMediaItem, looper, listener, compositionSettings)
    }
}
