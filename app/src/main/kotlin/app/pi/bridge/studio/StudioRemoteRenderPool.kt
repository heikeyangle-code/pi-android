package app.pi.bridge.studio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.SurfaceTexture
import android.opengl.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Deterministic multi-process HTML render pool.
 *
 * Batch partition is static: `batchIndex % (workerCount + 1) == 0` renders in the main-process
 * WebView, every other batch is assigned to a fixed remote worker process (no work stealing,
 * no prediction, no thermal governor). The main process owns all frame timing: it asks a worker
 * for an exact batch, waits for the post-commit frame to arrive in that worker's SurfaceTexture
 * (zero-copy cross-process Surface), then latches it. If a worker fails or times out it is marked
 * dead and its batches fall back to the main-process WebView on the next frame.
 */
internal class StudioRemoteRenderPool(
    private val appContext: Context,
    private val html: String,
    private val baseDir: File?,
    private val capturedCwd: String?,
    private val layout: StudioTileAtlas.AtlasLayout,
    private val authoredW: Int,
    private val authoredH: Int,
    private val fps: Int,
    private val timeOffsetMs: Long,
    private val bgColorArgb: Int,
    private val transparent: Boolean,
    val workerCount: Int,
    private val videoNaturalJson: String = "",
) {
    class Slot(
        val index: Int,
        val oesTexId: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface,
    ) {
        val stMatrix = FloatArray(16)
        val frameLock = Object()
        @Volatile var frameAvailable = false
        @Volatile var ready = false
        @Volatile var dead = false
        @Volatile var lastError: String? = null
        var messenger: Messenger? = null
        var connection: ServiceConnection? = null
        val pendingLock = Object()
        var pendingBatchId: Int = -1
        var pendingStartFrame: Int = -1
        var pendingDone: Boolean = false
        var pendingUnchanged: Boolean = false
        var pendingError: String? = null
        @Volatile var pendingVideoFx: String = ""
        val readyLatch = CountDownLatch(1)
    }

    val slots = ArrayList<Slot>()
    private var callbackThread: HandlerThread? = null
    private var htmlCacheFile: File? = null
    private val released = AtomicBoolean(false)
    @Volatile private var active = false

    companion object {
        fun crossProcessSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }

    fun isActive(): Boolean = active && !released.get()

    fun initializeOnGlThread(): Boolean {
        if (!crossProcessSupported() || released.get() || slots.isNotEmpty()) return false
        val cacheDir = appContext.cacheDir
        val htmlFile = File(cacheDir, "studio_remote_${System.nanoTime()}.html")
        runCatching { htmlFile.writeText(html, Charsets.UTF_8) }.onFailure { return false }
        htmlCacheFile = htmlFile
        val thread = HandlerThread("PiRemotePoolCb").apply { start() }
        callbackThread = thread
        val cbHandler = Handler(thread.looper)
        val replyMessenger = Messenger(object : Handler(thread.looper) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    StudioRenderWorkerService.MSG_READY -> {
                        val slot = slots.getOrNull(msg.arg1 - 1) ?: return
                        slot.ready = true
                        slot.readyLatch.countDown()
                    }
                    StudioRenderWorkerService.MSG_RENDERED -> {
                        val slot = slots.getOrNull(msg.arg1 - 1) ?: return
                        synchronized(slot.pendingLock) {
                            slot.pendingDone = true
                            slot.pendingUnchanged = msg.data?.getBoolean(StudioRenderWorkerService.KEY_UNCHANGED, false) == true
                            slot.pendingVideoFx = msg.data?.getString(StudioRenderWorkerService.KEY_VIDEO_FX).orEmpty()
                            slot.pendingLock.notifyAll()
                        }
                    }
                    StudioRenderWorkerService.MSG_ERROR -> {
                        val slot = slots.getOrNull(msg.arg1 - 1) ?: return
                        val err = msg.data?.getString(StudioRenderWorkerService.KEY_ERROR) ?: "worker error"
                        val batchId = msg.data?.getInt(StudioRenderWorkerService.KEY_BATCH_ID, -1) ?: -1
                        if (batchId >= 0) {
                            synchronized(slot.pendingLock) {
                                slot.pendingError = err
                                slot.pendingDone = true
                                slot.pendingLock.notifyAll()
                            }
                        } else {
                            slot.dead = true
                            slot.lastError = err
                            slot.readyLatch.countDown()
                        }
                    }
                }
            }
        })

        for (i in 0 until workerCount) {
            val oesTexId = StudioGpuEffects.createOesTextureId(nearestFilter = true)
            val st = SurfaceTexture(oesTexId)
            st.setDefaultBufferSize(layout.atlasW, layout.atlasH)
            val surface = Surface(st)
            val slot = Slot(index = i + 1, oesTexId = oesTexId, surfaceTexture = st, surface = surface)
            Matrix.setIdentityM(slot.stMatrix, 0)
            st.setOnFrameAvailableListener({
                synchronized(slot.frameLock) {
                    slot.frameAvailable = true
                    slot.frameLock.notifyAll()
                }
            }, cbHandler)
            slots.add(slot)

            val serviceClass = if (i == 0) StudioRenderWorkerService1::class.java else StudioRenderWorkerService2::class.java
            val intent = Intent(appContext, serviceClass)
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service == null || released.get()) {
                        slot.dead = true
                        slot.readyLatch.countDown()
                        return
                    }
                    val messenger = Messenger(service)
                    slot.messenger = messenger
                    val data = Bundle().apply {
                        putParcelable(StudioRenderWorkerService.KEY_SURFACE, surface)
                        putString(StudioRenderWorkerService.KEY_HTML_PATH, htmlFile.absolutePath)
                        putString(StudioRenderWorkerService.KEY_BASE_DIR, baseDir?.absolutePath)
                        putString(StudioRenderWorkerService.KEY_CWD, capturedCwd)
                        putInt(StudioRenderWorkerService.KEY_TILE_W, layout.tileW)
                        putInt(StudioRenderWorkerService.KEY_TILE_H, layout.tileH)
                        putInt(StudioRenderWorkerService.KEY_AUTHORED_W, authoredW)
                        putInt(StudioRenderWorkerService.KEY_AUTHORED_H, authoredH)
                        putInt(StudioRenderWorkerService.KEY_COLS, layout.cols)
                        putInt(StudioRenderWorkerService.KEY_ROWS, layout.rows)
                        putInt(StudioRenderWorkerService.KEY_FPS, fps)
                        putLong(StudioRenderWorkerService.KEY_TIME_OFFSET_MS, timeOffsetMs)
                        putInt(StudioRenderWorkerService.KEY_BG_COLOR, bgColorArgb)
                        putBoolean(StudioRenderWorkerService.KEY_TRANSPARENT, transparent)
                        putString(StudioRenderWorkerService.KEY_VIDEO_NATURAL, videoNaturalJson)
                    }
                    val msg = Message.obtain(null, StudioRenderWorkerService.MSG_INIT)
                    msg.data = data
                    msg.replyTo = replyMessenger
                    runCatching { messenger.send(msg) }.onFailure {
                        slot.dead = true
                        slot.lastError = it.message
                        slot.readyLatch.countDown()
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    markSlotDead(slot, "service disconnected")
                }

                override fun onBindingDied(name: ComponentName?) {
                    markSlotDead(slot, "binding died")
                }

                override fun onNullBinding(name: ComponentName?) {
                    markSlotDead(slot, "null binding")
                }
            }
            slot.connection = conn
            val bound = runCatching { appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (!bound) {
                slot.dead = true
                slot.lastError = "bindService failed"
                slot.readyLatch.countDown()
            }
        }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        for (slot in slots) {
            val remaining = deadline - System.nanoTime()
            if (remaining > 0L) {
                runCatching { slot.readyLatch.await(remaining, TimeUnit.NANOSECONDS) }
            }
            if (!slot.ready || slot.dead) slot.dead = true
        }
        active = slots.any { it.ready && !it.dead }
        return active
    }

    private fun markSlotDead(slot: Slot, reason: String) {
        slot.dead = true
        slot.lastError = reason
        synchronized(slot.pendingLock) {
            slot.pendingError = reason
            slot.pendingDone = true
            slot.pendingLock.notifyAll()
        }
        slot.readyLatch.countDown()
    }

    /** Returns 0 for local main-process rendering, or 1..workerCount for a remote slot. */
    fun ownerOf(batchIndex: Int): Int {
        if (!isActive()) return 0
        val owner = batchIndex % (workerCount + 1)
        if (owner == 0) return 0
        val slot = slots.getOrNull(owner - 1) ?: return 0
        return if (slot.ready && !slot.dead) owner else 0
    }

    fun isPending(slotIdx: Int, batchIndex: Int): Boolean {
        val slot = slots.getOrNull(slotIdx) ?: return false
        return synchronized(slot.pendingLock) {
            slot.pendingBatchId == batchIndex && !slot.pendingDone
        }
    }

    fun startRender(slotIdx: Int, batchIndex: Int, startFrame: Int): Boolean {
        val slot = slots.getOrNull(slotIdx) ?: return false
        if (slot.dead || !slot.ready) return false
        val messenger = slot.messenger ?: return false
        synchronized(slot.frameLock) {
            if (slot.frameAvailable) {
                slot.frameAvailable = false
                runCatching { slot.surfaceTexture.updateTexImage() }
            }
        }
        synchronized(slot.pendingLock) {
            slot.pendingBatchId = batchIndex
            slot.pendingStartFrame = startFrame
            slot.pendingDone = false
            slot.pendingUnchanged = false
            slot.pendingError = null
        }
        val msg = Message.obtain(null, StudioRenderWorkerService.MSG_RENDER)
        msg.data = Bundle().apply {
            putInt(StudioRenderWorkerService.KEY_BATCH_ID, batchIndex)
            putInt(StudioRenderWorkerService.KEY_START_FRAME, startFrame)
            putInt(StudioRenderWorkerService.KEY_BATCH_SIZE, layout.batchSize)
        }
        return runCatching { messenger.send(msg); true }.getOrDefault(false)
    }

    fun awaitRender(slotIdx: Int, batchIndex: Int, timeoutMs: Long = 8000L): Boolean {
        val slot = slots.getOrNull(slotIdx) ?: return false
        if (slot.dead) return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val unchanged: Boolean
        synchronized(slot.pendingLock) {
            if (slot.pendingBatchId != batchIndex) return false
            while (!slot.pendingDone) {
                val rem = deadline - System.nanoTime()
                if (rem <= 0L) break
                slot.pendingLock.wait((rem / 1_000_000L).coerceAtLeast(1L))
            }
            if (!slot.pendingDone) {
                slot.dead = true
                slot.lastError = "render timeout"
                return false
            }
            val err = slot.pendingError
            if (err != null) {
                slot.dead = true
                slot.lastError = err
                return false
            }
            unchanged = slot.pendingUnchanged
        }
        if (unchanged) return true
        synchronized(slot.frameLock) {
            if (!slot.frameAvailable) {
                val d2 = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400L)
                while (!slot.frameAvailable) {
                    val rem = d2 - System.nanoTime()
                    if (rem <= 0L) break
                    slot.frameLock.wait((rem / 1_000_000L).coerceAtLeast(1L))
                }
            }
            if (!slot.frameAvailable) {
                slot.dead = true
                slot.lastError = "frame timeout"
                return false
            }
            slot.frameAvailable = false
            runCatching {
                slot.surfaceTexture.updateTexImage()
                slot.surfaceTexture.getTransformMatrix(slot.stMatrix)
            }
        }
        return true
    }

    fun slotOesTexId(slotIdx: Int): Int = slots.getOrNull(slotIdx)?.oesTexId ?: 0

    fun slotVideoFx(slotIdx: Int): String? = slots.getOrNull(slotIdx)?.pendingVideoFx

    fun slotStMatrix(slotIdx: Int): FloatArray? = slots.getOrNull(slotIdx)?.stMatrix

    fun releaseOnGlThread() {
        if (!released.compareAndSet(false, true)) return
        active = false
        for (slot in slots) {
            runCatching {
                slot.messenger?.send(Message.obtain(null, StudioRenderWorkerService.MSG_SHUTDOWN))
            }
            runCatching { slot.connection?.let { appContext.unbindService(it) } }
            runCatching { slot.surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { slot.surface.release() }
            runCatching { slot.surfaceTexture.release() }
            runCatching { android.opengl.GLES20.glDeleteTextures(1, intArrayOf(slot.oesTexId), 0) }
        }
        slots.clear()
        runCatching { callbackThread?.quitSafely() }
        runCatching { htmlCacheFile?.delete() }
    }
}
