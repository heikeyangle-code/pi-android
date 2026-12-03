package app.pi.bridge.media

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import app.pi.bridge.VideoComposeEngine
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Helper for non-destructive `.pi-comp.json` draft files playable directly in real time via
 * Google's official Media3 `CompositionPlayer` (inside `PiMediaPlayer`) without waiting for
 * full MP4 encoding first.
 */
@OptIn(UnstableApi::class)
object CompositionDraftStore {

    const val DRAFT_SUFFIX = ".pi-comp.json"

    fun isCompositionDraftFile(pathOrName: String): Boolean =
        pathOrName.trim().lowercase(Locale.US).endsWith(DRAFT_SUFFIX)

    data class PreviewCompositionHandle(
        val composition: Composition,
        val spec: JSONObject,
        val estimatedDurationMs: Long,
        val width: Int,
        val height: Int,
        val overlayBitmaps: List<Bitmap>,
        val tempFiles: List<File> = emptyList(),
    ) {
        fun releaseBitmaps() {
            for (bmp in overlayBitmaps) {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
            for (f in tempFiles) {
                runCatching { if (f.exists()) f.delete() }
            }
        }
    }

    fun writeDraft(file: File, spec: JSONObject) {
        file.parentFile?.mkdirs()
        // Strip previewOnly so clicking "Export" from PiMediaPlayer produces a real media file.
        val clean = JSONObject(spec.toString())
        clean.optJSONObject("output")?.remove("previewOnly")
        file.writeText(clean.toString(2), Charsets.UTF_8)
    }

    fun loadForCompositionPlayer(context: Context, draftFile: File): PreviewCompositionHandle {
        val raw = draftFile.readText(Charsets.UTF_8)
        val spec = JSONObject(raw)
        val bitmaps = ArrayList<Bitmap>()
        val tempFiles = ArrayList<File>()
        return try {
            VideoComposeEngine.buildPreviewComposition(context.applicationContext, spec, bitmaps, tempFiles)
        } catch (err: Throwable) {
            for (bmp in bitmaps) runCatching { if (!bmp.isRecycled) bmp.recycle() }
            for (f in tempFiles) runCatching { if (f.exists()) f.delete() }
            throw err
        }
    }
}
