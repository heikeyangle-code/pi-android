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
 * Symmetric peer work-stealing frame cursor guaranteeing zero gaps, zero duplicates, and full
 * utilization of `R0` (in-process) alongside remote render-only peers `R1` / `R2`.
 */
internal class PeerFrameScheduler(
    private val totalFrames: Int,
) {
    private val lock = Any()
    private var nextUnassignedFrame = 0
    private val remoteOwners = HashMap<Int, Int>()
    private val remoteCounts = HashMap<Int, Int>()
    private val requeuedRanges = ArrayList<IntRange>()

    fun seedInitialAssigned(frameCount: Int) {
        synchronized(lock) {
            nextUnassignedFrame = maxOf(nextUnassignedFrame, frameCount.coerceAtLeast(0))
        }
    }

    private fun popRequeuedLocked(desiredCount: Int): IntRange? {
        if (requeuedRanges.isEmpty()) return null
        val head = requeuedRanges.removeAt(0)
        val count = minOf(desiredCount.coerceAtLeast(1), head.last - head.first + 1)
        val splitStart = head.first + count
        if (splitStart <= head.last) {
            requeuedRanges.add(0, splitStart..head.last)
        }
        return head.first until splitStart
    }

    fun requeueLocalRange(startFrame: Int, frameCount: Int) {
        synchronized(lock) {
            if (frameCount <= 0 || startFrame < 0 || startFrame >= totalFrames) return
            val endExclusive = minOf(totalFrames, startFrame + frameCount)
            if (endExclusive <= startFrame) return
            // Exclude any sub-ranges currently owned by active remote peers.
            val segments = ArrayList<IntRange>()
            var cursor = startFrame
            val sortedRemote = remoteCounts.entries
                .map { it.key until (it.key + it.value) }
                .sortedBy { it.first }
            for (r in sortedRemote) {
                if (r.last < cursor) continue
                if (r.first >= endExclusive) break
                if (r.first > cursor) {
                    segments.add(cursor until r.first)
                }
                cursor = maxOf(cursor, r.last + 1)
                if (cursor >= endExclusive) break
            }
            if (cursor < endExclusive) {
                segments.add(cursor until endExclusive)
            }
            if (segments.isEmpty()) return
            requeuedRanges.addAll(segments)
            requeuedRanges.sortBy { it.first }
            val merged = ArrayList<IntRange>(requeuedRanges.size)
            for (seg in requeuedRanges) {
                val prev = merged.lastOrNull()
                if (prev != null && prev.last + 1 >= seg.first) {
                    merged[merged.lastIndex] = prev.first..maxOf(prev.last, seg.last)
                } else {
                    merged.add(seg)
                }
            }
            requeuedRanges.clear()
            requeuedRanges.addAll(merged)
        }
    }

    fun claimNextForLocal(desiredCount: Int): IntRange? = synchronized(lock) {
        popRequeuedLocked(desiredCount)?.let { return it }
        if (nextUnassignedFrame >= totalFrames) return null
        val start = nextUnassignedFrame
        val count = minOf(desiredCount.coerceAtLeast(1), totalFrames - start)
        nextUnassignedFrame = start + count
        start until (start + count)
    }

    fun claimNextForRemote(slotIndex: Int, desiredCount: Int): IntRange? = synchronized(lock) {
        popRequeuedLocked(desiredCount)?.let { range ->
            val count = range.last - range.first + 1
            remoteOwners[range.first] = slotIndex
            remoteCounts[range.first] = count
            return range
        }
        if (nextUnassignedFrame >= totalFrames) return null
        val start = nextUnassignedFrame
        val count = minOf(desiredCount.coerceAtLeast(1), totalFrames - start)
        nextUnassignedFrame = start + count
        remoteOwners[start] = slotIndex
        remoteCounts[start] = count
        start until (start + count)
    }

    fun releaseRemoteClaim(startFrame: Int) {
        synchronized(lock) {
            remoteOwners.remove(startFrame)
            remoteCounts.remove(startFrame)
        }
    }

    /**
     * Returns the largest contiguous span starting at [frameIdx] (up to [desiredCount]) that
     * does NOT overlap any currently active remote peer claim, advancing `nextUnassignedFrame`
     * and trimming any overlapping entries from `requeuedRanges`.
     */
    fun maxFallbackSpanAt(frameIdx: Int, desiredCount: Int): Int = synchronized(lock) {
        if (frameIdx < 0 || desiredCount <= 0) return 0
        val upper = if (totalFrames > frameIdx) {
            minOf(desiredCount, totalFrames - frameIdx)
        } else {
            1
        }
        var allowed = upper
        for ((rStart, rCount) in remoteCounts) {
            val rEnd = rStart + rCount
            if (rStart <= frameIdx && frameIdx < rEnd) {
                return 0
            }
            if (rStart in (frameIdx + 1) until (frameIdx + allowed)) {
                allowed = rStart - frameIdx
            }
        }
        val safeAllowed = allowed.coerceAtLeast(1)
        val fbEnd = frameIdx + safeAllowed - 1
        if (requeuedRanges.isNotEmpty()) {
            val remaining = ArrayList<IntRange>(requeuedRanges.size)
            for (r in requeuedRanges) {
                if (r.last < frameIdx || r.first > fbEnd) {
                    remaining.add(r)
                } else {
                    if (r.first < frameIdx) {
                        remaining.add(r.first until frameIdx)
                    }
                    if (r.last > fbEnd) {
                        remaining.add((fbEnd + 1)..r.last)
                    }
                }
            }
            requeuedRanges.clear()
            requeuedRanges.addAll(remaining)
        }
        nextUnassignedFrame = maxOf(nextUnassignedFrame, frameIdx + safeAllowed)
        return safeAllowed
    }
}

/**
 * Closed-loop adaptive scaler driving progressive `0 -> 1 -> 2` peer activation and automatic
 * negative-return retirement based strictly on measured steady-state EWMA throughput, remaining
 * wall-clock work, and live RAM/swap headroom (zero hardcoded resolution or frame-count tables).
 */
internal class ClosedLoopScaler(
    private val bootCostMs: Double = 1_400.0,
) {
    enum class ScalingAction {
        HOLD,
        SCALE_UP_ONE,
        RETIRE_LAST,
    }

    data class ScalingInput(
        val ewmaMsPerFrame: Double,
        val activeRemoteNodes: Int,
        val pendingRemoteNodes: Int,
        val maxRemoteNodes: Int,
        val safeRamExtraNodes: Int,
        val remainingFrames: Int,
    )

    internal var baselineMsBeforeScale: Double = 0.0
        private set
    internal var batchesSinceLastScale: Int = 0
        private set
    internal var hardwareSaturated: Boolean = false
        private set

    fun onBatchSettled(activeRemoteNodes: Int) {
        if (activeRemoteNodes > 0) {
            batchesSinceLastScale++
        }
    }

    fun onScaleUpStarted(currentEwmaMsPerFrame: Double) {
        baselineMsBeforeScale = currentEwmaMsPerFrame
        batchesSinceLastScale = 0
    }

    fun evaluate(input: ScalingInput): ScalingAction {
        if (input.pendingRemoteNodes > 0 || input.ewmaMsPerFrame <= 0.0) {
            return ScalingAction.HOLD
        }

        // Actively shed remote peers if live RAM or thermal headroom drops mid-render.
        if (input.activeRemoteNodes > 0 && input.safeRamExtraNodes < input.activeRemoteNodes) {
            hardwareSaturated = true
            baselineMsBeforeScale = 0.0
            return ScalingAction.RETIRE_LAST
        }

        // Closed-loop post-scale check once the newly added node has settled for >= 3 windows.
        if (input.activeRemoteNodes > 0 && baselineMsBeforeScale > 0.0 && batchesSinceLastScale >= 3) {
            val gain = baselineMsBeforeScale / input.ewmaMsPerFrame
            if (gain < 0.98) {
                hardwareSaturated = true
                baselineMsBeforeScale = 0.0
                return ScalingAction.RETIRE_LAST
            }
            if (gain < 1.15) {
                hardwareSaturated = true
                baselineMsBeforeScale = 0.0
                return ScalingAction.HOLD
            }
        }

        // Progressive scale-up: always add at most 1 peer at a time and re-measure before adding more.
        if (
            !hardwareSaturated &&
            input.activeRemoteNodes < input.maxRemoteNodes &&
            input.safeRamExtraNodes > input.activeRemoteNodes
        ) {
            if (input.ewmaMsPerFrame <= 12.0 || input.remainingFrames < 24) {
                return ScalingAction.HOLD
            }
            val remainingMs = input.remainingFrames.toDouble() * input.ewmaMsPerFrame
            if (input.activeRemoteNodes == 0) {
                if (remainingMs >= bootCostMs * 2.5) {
                    onScaleUpStarted(input.ewmaMsPerFrame)
                    return ScalingAction.SCALE_UP_ONE
                }
            } else {
                val settled = batchesSinceLastScale >= 3 && baselineMsBeforeScale > 0.0
                val provenGain = settled && (baselineMsBeforeScale / input.ewmaMsPerFrame) >= 1.20
                if (provenGain && remainingMs >= bootCostMs * 4.2) {
                    onScaleUpStarted(input.ewmaMsPerFrame)
                    return ScalingAction.SCALE_UP_ONE
                }
            }
        }

        return ScalingAction.HOLD
    }
}

/**
 * Dynamic work-stealing pool of isolated render-only [StudioSurfaceRendererService] nodes.
 *
 * Architectural guarantees:
 * - **Single Hardware Encoder**: Remote nodes own ZERO `MediaCodec` instances and write ZERO MP4s.
 * - **Zero-Copy GPU Transport**: Each remote node renders into a Binder-transferred `Surface`
 *   backed by a `SurfaceTexture` owned on the main process's Media3 GL thread.
 * - **Symmetric Peer Scheduling**: `R0`, `R1`, and `R2` draw contiguously from [PeerFrameScheduler]
 *   so `R0` never goes idle when remote peers are active.
 * - **Closed-Loop Adaptive Scaling**: [ClosedLoopScaler] continuously watches EWMA throughput,
 *   scales `0 -> 1 -> 2` only when each step proves real net speedup, and auto-retires on contention.
 * - **Seamless Fault Recovery**: If a remote process dies or times out, ONLY that batch is marked
 *   failed so `R0` renders those exact frames inline with zero dropped frames.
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
        @Volatile var retired: Boolean = false
        @Volatile var busy: Boolean = false
        @Volatile var attempted: Boolean = false
        @Volatile var messenger: Messenger? = null
        @Volatile var connection: ServiceConnection? = null
        @Volatile var currentBatch: AssignedBatch? = null
    }

    private val remoteLayout: StudioTileAtlas.AtlasLayout =
        StudioTileAtlas.selectAtlasLayout(
            tileW = tileW,
            tileH = tileH,
            html = strippedHtml,
            totalFrames = totalFrames,
            staticSinglePaint = false,
            transparentBackground = false,
            maxTiles = 2,
            availableRamBytes = StudioRenderBoost.queryMemorySnapshot(appContext).availBytes,
        )

    private val scheduler = PeerFrameScheduler(totalFrames)
    private val scaler = ClosedLoopScaler()
    private val schedulerLock = Any()
    private val slots = ArrayList<RemoteSurfaceSlot>(2)
    private val inFlightBatches = HashMap<Int, AssignedBatch>()
    private val nextBatchId = AtomicInteger(1)
    private val released = AtomicBoolean(false)
    private val peakActiveRemote = AtomicInteger(0)

    fun peakWorkersUsed(): Int = 1 + peakActiveRemote.get()

    private val callbackThread = HandlerThread("PiStudioRemoteOesCb").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)
    private val replyThread = HandlerThread("PiStudioRemoteReply").apply { start() }
    private val replyHandler = Handler(replyThread.looper) { msg ->
        handleServiceReply(msg)
        true
    }
    private val replyMessenger = Messenger(replyHandler)

    @Volatile private var htmlCacheFile: File? = null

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

    fun seedInitialLocalBatch(frameCount: Int) {
        scheduler.seedInitialAssigned(frameCount)
    }

    fun claimNextLocalBatch(desiredCount: Int): IntRange? =
        scheduler.claimNextForLocal(desiredCount)

    fun requeueLocalBatch(startFrame: Int, frameCount: Int) {
        scheduler.requeueLocalRange(startFrame, frameCount)
    }

    fun maxLocalFallbackSpan(frameIdx: Int, desiredCount: Int): Int =
        scheduler.maxFallbackSpanAt(frameIdx, desiredCount)

    fun onThroughputSample(
        ewmaMsPerFrame: Double,
        remainingFrames: Int,
    ) {
        if (released.get() || !crossProcessSurfaceSupported) return
        val activeCount: Int
        val pendingCount: Int
        val maxNodes: Int
        synchronized(schedulerLock) {
            if (slots.isEmpty()) return
            maxNodes = slots.size
            activeCount = slots.count { it.ready && !it.dead && !it.retired }
            pendingCount = slots.count { it.bound && !it.ready && !it.dead && !it.retired }
        }
        if (pendingCount == 0) {
            scaler.onBatchSettled(activeCount)
        }
        val safeRamNodes = StudioRenderBoost.safeExtraChromiumWorkers(appContext, maxAllowed = maxNodes)
        val action = scaler.evaluate(
            ClosedLoopScaler.ScalingInput(
                ewmaMsPerFrame = ewmaMsPerFrame,
                activeRemoteNodes = activeCount,
                pendingRemoteNodes = pendingCount,
                maxRemoteNodes = maxNodes,
                safeRamExtraNodes = safeRamNodes,
                remainingFrames = remainingFrames,
            ),
        )
        when (action) {
            ClosedLoopScaler.ScalingAction.HOLD -> Unit
            ClosedLoopScaler.ScalingAction.SCALE_UP_ONE -> scaleUpOneAsync()
            ClosedLoopScaler.ScalingAction.RETIRE_LAST -> retireLastNode()
        }
    }

    private fun ensureHtmlCacheFile(): File? {
        htmlCacheFile?.takeIf { it.isFile }?.let { return it }
        return runCatching {
            val dir = File(appContext.cacheDir, "studio_remote_html").apply { mkdirs() }
            File(dir, "comp_${System.nanoTime()}.html").also { f ->
                f.writeText(strippedHtml, Charsets.UTF_8)
                htmlCacheFile = f
            }
        }.getOrNull()
    }

    private fun scaleUpOneAsync() {
        val nextSlot = synchronized(schedulerLock) {
            slots.firstOrNull { !it.attempted && !it.dead && !it.retired }?.also { it.attempted = true }
        } ?: return
        val cacheFile = ensureHtmlCacheFile() ?: return
        Thread({
            if (!released.get() && crossProcessSurfaceSupported && !nextSlot.dead && !nextSlot.retired) {
                bindSlot(nextSlot, cacheFile)
            }
        }, "PiStudioRemoteBind${nextSlot.slotIndex}").start()
    }

    private fun retireLastNode() {
        val target = synchronized(schedulerLock) {
            slots.lastOrNull { it.ready && !it.dead && !it.retired }?.also { it.retired = true }
        } ?: return
        if (!target.busy) {
            markSlotDead(target, "Retired by closed-loop scaler due to contention")
        }
    }

    private fun bindSlot(slot: RemoteSurfaceSlot, cacheFile: File) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (released.get() || slot.dead || slot.retired) {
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
                if (released.get() || slot.dead || slot.retired) {
                    unbindSlotSafe(slot)
                    return
                }
                // Health handshake: confirm cross-process BufferQueue actually delivered frame 0.
                var delivered = slot.oesSync.currentProducedSeq() > 0L
                if (!delivered) {
                    delivered = slot.oesSync.awaitFrameAfter(0L, 250L) {
                        released.get() || slot.dead || slot.retired
                    }
                }
                if (!delivered) {
                    crossProcessSurfaceSupported = false
                    markSlotDead(slot, "Cross-process Surface delivered 0 frames on health handshake")
                    return
                }
                slot.ready = true
                val liveRemote = synchronized(schedulerLock) {
                    slots.count { it.ready && !it.dead && !it.retired }
                }
                while (true) {
                    val prev = peakActiveRemote.get()
                    if (liveRemote <= prev || peakActiveRemote.compareAndSet(prev, liveRemote)) break
                }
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
                scheduler.releaseRemoteClaim(batchToWake.startFrame)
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
            if (released.get() || !slot.ready || slot.dead || slot.retired || slot.busy) return
            val m = slot.messenger ?: return
            val range = scheduler.claimNextForRemote(slot.slotIndex, slot.layout.batchSize) ?: return
            val start = range.first
            val count = range.last - range.first + 1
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
            val gotGpuFrame = slot.oesSync.awaitFrameAfter(batch.baselineSeq, 450L) {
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
        val shouldRetire: Boolean
        synchronized(schedulerLock) {
            inFlightBatches.remove(batch.startFrame)
            scheduler.releaseRemoteClaim(batch.startFrame)
            if (slot.currentBatch === batch) {
                slot.currentBatch = null
                slot.busy = false
            }
            shouldRetire = slot.retired
        }
        if (shouldRetire) {
            markSlotDead(slot, "Retired after consuming final batch")
        } else {
            assignNextBatch(slot)
        }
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
            scheduler.releaseRemoteClaim(b.startFrame)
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
    }
}
