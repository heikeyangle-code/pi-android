package app.pi.bridge.studio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dynamic work-stealing pool of isolated render-only [StudioSurfaceRendererService] nodes.
 *
 * Architectural guarantees:
 * - **Single Hardware Encoder**: Remote nodes own ZERO `MediaCodec` instances and write ZERO MP4s.
 * - **Zero-Copy GPU Transport**: Each remote node renders into a Binder-transferred `Surface`
 *   backed by a `SurfaceTexture` owned on the main process's Media3 GL thread.
 * - **Measured Activation**: Stays at 0 remote processes unless calibration proves single-process
 *   throughput is CPU/JS/VSync-limited AND remaining runtime + RAM/swap headroom justify spawn cost.
 * - **Seamless Fault Recovery**: If a remote process dies or times out, ONLY that batch is marked
 *   failed so the local `R0` WebView renders those exact frames inline with zero dropped frames.
 */
@OptIn(UnstableApi::class)
internal class StudioRemoteSurfacePool(
    private val appContext: Context,
    private val strippedHtml: String,
    private val baseDir: File?,
    private val capturedCwd: String?,
    private val tileW: Int,
    private val tileH: Int,
    private val authoredW: Int,
    private val authoredH: Int,
    private val fps: Int,
    private val timeOffsetMs: Long,
    private val totalFrames: Int,
    private val bgColorArgb: Int,
) {
    internal class AssignedBatch(
        val batchId: Int,
        val slot: RemoteSurfaceSlot,
        val startFrame: Int,
        val frameCount: Int,
        val baselineSeq: Long,
        val doneLatch: CountDownLatch = CountDownLatch(1),
        @Volatile var unchanged: Boolean = false,
        @Volatile var errorMessage: String? = null,
        @Volatile var latched: Boolean = false,
    )

    internal class RemoteSurfaceSlot(
        val slotIndex: Int,
        val serviceClass: Class<out StudioSurfaceRendererService>,
        val layout: StudioTileAtlas.AtlasLayout,
        val oesTexId: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface,
        val stMatrix: FloatArray,
        val oesSync: StudioGpuEffects.OesFrameSync,
    ) {
        @Volatile var bound: Boolean = false
        @Volatile var ready: Boolean = false
        @Volatile var dead: Boolean = false
        @Volatile var busy: Boolean = false
        @Volatile var messenger: Messenger? = null
        @Volatile var connection: ServiceConnection? = null
        @Volatile var currentBatch: AssignedBatch? = null
    }

    private val is4K: Boolean =
        tileW.toLong() * tileH.toLong() >= 3840L * 2160L || maxOf(tileW, tileH) >= 3840

    private val remoteLayout: StudioTileAtlas.AtlasLayout =
        StudioTileAtlas.selectAtlasLayout(
            tileW = tileW,
            tileH = tileH,
            html = strippedHtml,
            totalFrames = totalFrames,
            staticSinglePaint = false,
            transparentBackground = false,
            maxTiles = 2,
        )

    private val schedulerLock = Any()
    private val slots = ArrayList<RemoteSurfaceSlot>(2)
    private val inFlightBatches = HashMap<Int, AssignedBatch>()
    private val nextBatchId = AtomicInteger(1)
    private val activationAttempted = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    private val callbackThread = HandlerThread("PiStudioRemoteOesCb").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)
    private val replyThread = HandlerThread("PiStudioRemoteReply").apply { start() }
    private val replyHandler = Handler(replyThread.looper) { msg ->
        handleServiceReply(msg)
        true
    }
    private val replyMessenger = Messenger(replyHandler)

    @Volatile private var htmlCacheFile: File? = null
    @Volatile private var localCursorFrame: Int = 0
    @Volatile private var localBatchSize: Int = 1
    @Volatile private var nextUnassignedFrame: Int = 0

    /**
     * Pre-allocates up to 2 lightweight GL OES textures & `SurfaceTexture`s on Media3's GL thread
     * before rendering begins. Gralloc framebuffers are NOT allocated until a remote node
     * actually binds and calls `createVirtualDisplay`.
     */
    fun allocateSlotsOnGlThread() {
        if (!crossProcessSurfaceSupported || slots.isNotEmpty() || released.get()) return
        val serviceClasses: List<Class<out StudioSurfaceRendererService>> = listOf(
            StudioSurfaceRendererService1::class.java,
            StudioSurfaceRendererService2::class.java,
        )
        for ((idx, cls) in serviceClasses.withIndex()) {
            val oesTexId = StudioGpuEffects.createOesTextureId(nearestFilter = remoteLayout.isTiled)
            val st = SurfaceTexture(oesTexId)
            st.setDefaultBufferSize(remoteLayout.atlasW, remoteLayout.atlasH)
            val sync = StudioGpuEffects.OesFrameSync()
            st.setOnFrameAvailableListener({ sync.onFrameAvailable() }, callbackHandler)
            val surface = Surface(st)
            val matrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
            slots.add(
                RemoteSurfaceSlot(
                    slotIndex = idx + 1,
                    serviceClass = cls,
                    layout = remoteLayout,
                    oesTexId = oesTexId,
                    surfaceTexture = st,
                    surface = surface,
                    stMatrix = matrix,
                    oesSync = sync,
                ),
            )
        }
    }

    fun updateLocalCursor(frameIdx: Int, batchSize: Int) {
        synchronized(schedulerLock) {
            localCursorFrame = maxOf(localCursorFrame, frameIdx)
            localBatchSize = batchSize.coerceAtLeast(1)
            val safeFloor = frameIdx + localBatchSize
            if (nextUnassignedFrame < safeFloor) {
                nextUnassignedFrame = safeFloor
            }
        }
    }

    /**
     * Atomically reserves `[startFrame .. startFrame + allowed - 1]` for the local `R0` WebView
     * so remote nodes `R1`/`R2` can never claim or double-render the same frames.
     */
    fun tryReserveLocalBatch(startFrame: Int, maxCount: Int): Int {
        if (maxCount <= 0) return 0
        synchronized(schedulerLock) {
            if (inFlightBatches.containsKey(startFrame)) return 0
            val count = minOf(maxCount, (totalFrames - startFrame).coerceAtLeast(0))
            if (count <= 0) return 0
            for (f in startFrame until startFrame + count) {
                if (inFlightBatches.values.any { f >= it.startFrame && f < it.startFrame + it.frameCount }) {
                    val allowed = f - startFrame
                    if (allowed > 0) {
                        nextUnassignedFrame = maxOf(nextUnassignedFrame, startFrame + allowed)
                    }
                    return allowed
                }
            }
            nextUnassignedFrame = maxOf(nextUnassignedFrame, startFrame + count)
            return count
        }
    }

    fun maybeActivateAsync(
        measuredMsPerFrame: Double,
        remainingFrames: Int,
    ) {
        if (released.get() || !crossProcessSurfaceSupported || slots.isEmpty()) return
        if (!activationAttempted.compareAndSet(false, true)) return

        val safeRamNodes = StudioRenderBoost.safeExtraChromiumWorkers(appContext, maxAllowed = slots.size)
        val count = decideExtraNodes(
            measuredMsPerFrame = measuredMsPerFrame,
            remainingFrames = remainingFrames,
            safeRamNodes = safeRamNodes,
            is4K = is4K,
        )
        if (count <= 0) return

        val cacheFile = runCatching {
            val dir = File(appContext.cacheDir, "studio_remote_html").apply { mkdirs() }
            File(dir, "comp_${System.nanoTime()}.html").also { f ->
                f.writeText(strippedHtml, Charsets.UTF_8)
            }
        }.getOrNull() ?: return
        htmlCacheFile = cacheFile

        val targetSlots = slots.take(count)
        Thread({
            for (slot in targetSlots) {
                if (released.get() || !crossProcessSurfaceSupported) break
                bindSlot(slot, cacheFile)
            }
        }, "PiStudioRemoteBind").start()
    }

    private fun bindSlot(slot: RemoteSurfaceSlot, cacheFile: File) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (released.get() || slot.dead) {
                    unbindSlotSafe(slot)
                    return
                }
                val remote = Messenger(service)
                slot.messenger = remote
                val initTimes = DoubleArray(slot.layout.batchSize) {
                    StudioTileAtlas.frameTimeMs(0, fps, timeOffsetMs)
                }
                val initBundle = Bundle().apply {
                    putParcelable(StudioSurfaceRendererService.KEY_SURFACE, slot.surface)
                    putString(StudioSurfaceRendererService.KEY_HTML_PATH, cacheFile.absolutePath)
                    putString(StudioSurfaceRendererService.KEY_BASE_DIR, baseDir?.absolutePath)
                    putString(StudioSurfaceRendererService.KEY_CWD, capturedCwd)
                    putInt(StudioSurfaceRendererService.KEY_TILE_W, tileW)
                    putInt(StudioSurfaceRendererService.KEY_TILE_H, tileH)
                    putInt(StudioSurfaceRendererService.KEY_AUTHORED_W, authoredW)
                    putInt(StudioSurfaceRendererService.KEY_AUTHORED_H, authoredH)
                    putInt(StudioSurfaceRendererService.KEY_ATLAS_COLS, slot.layout.cols)
                    putInt(StudioSurfaceRendererService.KEY_ATLAS_ROWS, slot.layout.rows)
                    putInt(StudioSurfaceRendererService.KEY_BG_COLOR, bgColorArgb)
                    putDoubleArray(StudioSurfaceRendererService.KEY_INIT_TIMES_MS, initTimes)
                }
                val msg = Message.obtain(null, StudioSurfaceRendererService.MSG_INIT).apply {
                    arg1 = slot.slotIndex
                    data = initBundle
                    replyTo = replyMessenger
                }
                runCatching { remote.send(msg) }.onFailure {
                    markSlotDead(slot, "Failed sending MSG_INIT: ${it.message}")
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                markSlotDead(slot, "Remote service disconnected")
            }
        }
        slot.connection = conn
        val intent = Intent(appContext, slot.serviceClass)
        val ok = runCatching {
            appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrDefault(false)
        slot.bound = ok
        if (!ok) {
            markSlotDead(slot, "bindService returned false")
        }
    }

    private fun handleServiceReply(msg: Message) {
        val data = msg.data
        when (msg.what) {
            StudioSurfaceRendererService.MSG_READY -> {
                val slot = findSlotByIndex(msg.arg1) ?: return
                if (released.get() || slot.dead) return
                // Health handshake: confirm cross-process BufferQueue actually delivered frame 0.
                var delivered = slot.oesSync.currentProducedSeq() > 0L
                if (!delivered) {
                    delivered = slot.oesSync.awaitFrameAfter(0L, 250L) {
                        released.get() || slot.dead
                    }
                }
                if (!delivered) {
                    crossProcessSurfaceSupported = false
                    markSlotDead(slot, "Cross-process Surface delivered 0 frames on health handshake")
                    return
                }
                slot.ready = true
                assignNextBatch(slot)
            }
            StudioSurfaceRendererService.MSG_BATCH_DONE -> {
                val batchId = data.getInt(StudioSurfaceRendererService.KEY_BATCH_ID, -1)
                val unchanged = data.getBoolean(StudioSurfaceRendererService.KEY_UNCHANGED, false)
                val batch = synchronized(schedulerLock) {
                    slots.firstOrNull { it.currentBatch?.batchId == batchId }?.currentBatch
                } ?: return
                batch.unchanged = unchanged
                batch.doneLatch.countDown()
            }
            StudioSurfaceRendererService.MSG_ERROR -> {
                val batchId = data.getInt(StudioSurfaceRendererService.KEY_BATCH_ID, -1)
                val errMsg = data.getString(StudioSurfaceRendererService.KEY_ERROR_MESSAGE) ?: "Remote error"
                if (batchId >= 0) {
                    val slot = synchronized(schedulerLock) {
                        slots.firstOrNull { it.currentBatch?.batchId == batchId }
                    }
                    if (slot != null) {
                        slot.currentBatch?.errorMessage = errMsg
                        slot.currentBatch?.doneLatch?.countDown()
                        markSlotDead(slot, errMsg)
                    }
                } else {
                    val pending = findSlotByIndex(msg.arg1)
                    if (pending != null) {
                        markSlotDead(pending, errMsg)
                    }
                }
            }
        }
    }

    private fun findSlotByIndex(slotIndex: Int): RemoteSurfaceSlot? = synchronized(schedulerLock) {
        if (slotIndex > 0) {
            slots.firstOrNull { it.slotIndex == slotIndex }
        } else {
            slots.firstOrNull { it.bound && !it.ready && !it.dead && it.messenger != null }
        }
    }

    private fun markSlotDead(slot: RemoteSurfaceSlot, @Suppress("UNUSED_PARAMETER") reason: String) {
        val batchToWake: AssignedBatch?
        synchronized(schedulerLock) {
            if (slot.dead) return
            slot.dead = true
            slot.ready = false
            slot.busy = false
            batchToWake = slot.currentBatch
            slot.currentBatch = null
            if (batchToWake != null) {
                inFlightBatches.remove(batchToWake.startFrame)
            }
        }
        batchToWake?.errorMessage = reason
        batchToWake?.doneLatch?.countDown()
        unbindSlotSafe(slot)
    }

    private fun unbindSlotSafe(slot: RemoteSurfaceSlot) {
        val remote = slot.messenger
        slot.messenger = null
        if (remote != null) {
            runCatching {
                remote.send(Message.obtain(null, StudioSurfaceRendererService.MSG_SHUTDOWN))
            }
        }
        val conn = slot.connection
        slot.connection = null
        if (slot.bound && conn != null) {
            slot.bound = false
            runCatching { appContext.unbindService(conn) }
        }
    }

    private fun assignNextBatch(slot: RemoteSurfaceSlot) {
        val batch: AssignedBatch
        val timesMs: DoubleArray
        val remote: Messenger
        synchronized(schedulerLock) {
            if (released.get() || !slot.ready || slot.dead || slot.busy) return
            val m = slot.messenger ?: return
            val safeFloor = localCursorFrame + localBatchSize
            val start = maxOf(nextUnassignedFrame, safeFloor)
            if (start >= totalFrames) return
            val count = minOf(slot.layout.batchSize, totalFrames - start)
            nextUnassignedFrame = start + count
            val id = nextBatchId.getAndIncrement()
            batch = AssignedBatch(
                batchId = id,
                slot = slot,
                startFrame = start,
                frameCount = count,
                baselineSeq = slot.oesSync.currentProducedSeq(),
            )
            slot.currentBatch = batch
            slot.busy = true
            inFlightBatches[start] = batch
            val lastValidTime = StudioTileAtlas.frameTimeMs(start + count - 1, fps, timeOffsetMs)
            timesMs = DoubleArray(slot.layout.batchSize) { i ->
                if (i < count) {
                    StudioTileAtlas.frameTimeMs(start + i, fps, timeOffsetMs)
                } else {
                    lastValidTime
                }
            }
            remote = m
        }
        val msg = Message.obtain(null, StudioSurfaceRendererService.MSG_RENDER_BATCH).apply {
            data = Bundle().apply {
                putInt(StudioSurfaceRendererService.KEY_BATCH_ID, batch.batchId)
                putDoubleArray(StudioSurfaceRendererService.KEY_TIMES_MS, timesMs)
            }
            replyTo = replyMessenger
        }
        runCatching { remote.send(msg) }.onFailure { err ->
            markSlotDead(slot, "Failed sending MSG_RENDER_BATCH: ${err.message}")
        }
    }

    fun findInFlightBatchStartingAt(frameIdx: Int): AssignedBatch? = synchronized(schedulerLock) {
        inFlightBatches[frameIdx]
    }

    fun awaitAndLatchRemoteBatch(batch: AssignedBatch): Boolean {
        val slot = batch.slot
        val completed = runCatching {
            batch.doneLatch.await(4_000L, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!completed || released.get() || slot.dead || batch.errorMessage != null) {
            markSlotDead(slot, batch.errorMessage ?: "Remote batch ${batch.batchId} timed out")
            return false
        }
        if (!batch.unchanged) {
            val gotGpuFrame = slot.oesSync.awaitFrameAfter(batch.baselineSeq, 250L) {
                released.get() || slot.dead
            }
            if (!gotGpuFrame) {
                markSlotDead(slot, "Remote SurfaceTexture timed out waiting for GPU buffer")
                return false
            }
            val updated = runCatching {
                slot.oesSync.consumeLatestAll {
                    slot.surfaceTexture.updateTexImage()
                    slot.surfaceTexture.getTransformMatrix(slot.stMatrix)
                }
                true
            }.getOrDefault(false)
            if (!updated) {
                markSlotDead(slot, "updateTexImage failed on remote SurfaceTexture")
                return false
            }
        }
        batch.latched = true
        return true
    }

    fun onRemoteBatchConsumed(batch: AssignedBatch) {
        val slot = batch.slot
        synchronized(schedulerLock) {
            inFlightBatches.remove(batch.startFrame)
            if (slot.currentBatch === batch) {
                slot.currentBatch = null
                slot.busy = false
            }
        }
        assignNextBatch(slot)
    }

    fun releaseOnGlThread() {
        if (!released.compareAndSet(false, true)) return
        val snapshotSlots: List<RemoteSurfaceSlot>
        val pendingLatches: List<AssignedBatch>
        synchronized(schedulerLock) {
            snapshotSlots = slots.toList()
            pendingLatches = inFlightBatches.values.toList()
            inFlightBatches.clear()
            slots.clear()
        }
        for (b in pendingLatches) {
            b.errorMessage = "Pool released"
            b.doneLatch.countDown()
        }
        for (slot in snapshotSlots) {
            slot.dead = true
            slot.ready = false
            slot.busy = false
            unbindSlotSafe(slot)
            runCatching { slot.surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { slot.surface.release() }
            runCatching { slot.surfaceTexture.release() }
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(slot.oesTexId), 0) }
        }
        runCatching { callbackThread.quitSafely() }
        runCatching { replyThread.quitSafely() }
        runCatching { htmlCacheFile?.delete() }
        htmlCacheFile = null
    }

    companion object {
        @Volatile
        internal var crossProcessSurfaceSupported: Boolean = true

        /**
         * Pure runtime calibration policy deciding how many isolated render-only remote
         * WebView nodes to bind after measuring real single-process throughput.
         */
        internal fun decideExtraNodes(
            measuredMsPerFrame: Double,
            remainingFrames: Int,
            safeRamNodes: Int,
            is4K: Boolean,
        ): Int {
            if (safeRamNodes <= 0 || remainingFrames < 40) return 0
            // Already hitting >= 74 fps in a single process: skip remote spawn overhead completely.
            if (measuredMsPerFrame <= 13.5) return 0
            val estimatedRemainingMs = remainingFrames.toDouble() * measuredMsPerFrame
            if (estimatedRemainingMs < 4_000.0) return 0
            if (is4K) return minOf(1, safeRamNodes)
            return if (estimatedRemainingMs >= 10_000.0 && safeRamNodes >= 2) 2 else 1
        }
    }
}
