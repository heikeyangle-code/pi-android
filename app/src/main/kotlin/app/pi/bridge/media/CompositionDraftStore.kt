package app.pi.bridge.media

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.studio.PiStudioEngine
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Helper for non-destructive `.pi-comp.json` / `.pi-studio.json` draft files playable directly
 * in real time via Google's official Media3 `CompositionPlayer` (inside `PiMediaPlayer`) without
 * waiting for full MP4 encoding first.
 */
@OptIn(UnstableApi::class)
object CompositionDraftStore {

    const val DRAFT_SUFFIX = ".pi-comp.json"
    const val STUDIO_DRAFT_SUFFIX = ".pi-studio.json"

    fun isCompositionDraftFile(pathOrName: String): Boolean {
        val low = pathOrName.trim().lowercase(Locale.US)
        return low.endsWith(DRAFT_SUFFIX) || low.endsWith(STUDIO_DRAFT_SUFFIX)
    }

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
        // Strip previewOnly / draft so clicking "Export" from PiMediaPlayer produces a real media file.
        val clean = JSONObject(spec.toString())
        clean.remove("draft")
        clean.optJSONObject("output")?.remove("previewOnly")
        if (clean.optString("cwd", "").isBlank()) {
            val activeCwd = MediaPathResolver.currentRequestCwd()
            if (!activeCwd.isNullOrBlank()) {
                clean.put("cwd", activeCwd)
            }
        }
        file.writeText(clean.toString(2), Charsets.UTF_8)
    }

    fun loadForCompositionPlayer(context: Context, draftFile: File): PreviewCompositionHandle {
        val raw = draftFile.readText(Charsets.UTF_8)
        val spec = JSONObject(raw)
        val appContext = context.applicationContext
        val cwd = spec.optString("cwd", "").ifBlank { draftFile.parentFile?.absolutePath }
        val tempFiles = ArrayList<File>()
        return try {
            MediaPathResolver.withRequestCwd(appContext, cwd) {
                PiStudioEngine.buildLivePreviewComposition(appContext, spec, tempFiles)
            }
        } catch (err: Throwable) {
            for (f in tempFiles) runCatching { if (f.exists()) f.delete() }
            throw err
        }
    }
}
