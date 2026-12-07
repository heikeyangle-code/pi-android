package app.pi.domain

import android.net.Uri
import app.pi.ui.OverlaySlot
import app.pi.ui.OverlayState
import app.pi.ui.OverlayView
import app.pi.ui.PiSessionViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Application-level domain repository owning navigation overlay visibility,
 * incoming Android share intents, missing-CWD recovery prompts, model picker seed,
 * and the single-use `NavRequest` high-watermark sequence.
 *
 * Kept strictly separate from `UiState` so stale state snapshots can never
 * resurrect a dismissed overlay or replay an already-consumed navigation request.
 */
class NavigationOverlayRepository {

    private val _overlay = MutableStateFlow<OverlayState?>(null)
    val overlay: StateFlow<OverlayState?> = _overlay.asStateFlow()

    private val shareSeq = AtomicLong(0L)
    private val _pendingShare = MutableStateFlow<PiSessionViewModel.IncomingShare?>(null)
    val pendingShare: StateFlow<PiSessionViewModel.IncomingShare?> = _pendingShare.asStateFlow()

    internal val _cwdMissing = MutableStateFlow<PiSessionViewModel.CwdMissingPrompt?>(null)
    val cwdMissing: StateFlow<PiSessionViewModel.CwdMissingPrompt?> = _cwdMissing.asStateFlow()

    internal val _modelPickerSeed = MutableStateFlow("")
    val modelPickerSeed: StateFlow<String> = _modelPickerSeed.asStateFlow()

    private var navIssued = 0L
    private var navHandled = 0L

    fun issueNavSeq(): Long {
        navIssued += 1
        return navIssued
    }

    fun claimNavSeq(seq: Long): Boolean {
        if (seq <= navHandled || seq > navIssued) return false
        navHandled = seq
        return true
    }

    fun discardPendingNav() {
        navHandled = navIssued
    }

    fun raiseOverlay(slot: OverlaySlot, view: OverlayView) {
        _overlay.value = OverlayState(slot, view)
    }

    fun closeOverlay() {
        _overlay.value = null
        discardPendingNav()
    }

    fun enqueueIncomingShare(text: String?, uris: List<Uri>) {
        val cleanText = text?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanText == null && uris.isEmpty()) return
        _pendingShare.value = PiSessionViewModel.IncomingShare(
            id = shareSeq.incrementAndGet(),
            text = cleanText,
            uris = uris,
        )
    }

    fun consumeIncomingShare(id: Long) {
        if (_pendingShare.value?.id == id) {
            _pendingShare.value = null
        }
    }

    fun setModelPickerSeed(seed: String) {
        _modelPickerSeed.value = seed
    }

    fun setCwdMissing(prompt: PiSessionViewModel.CwdMissingPrompt?) {
        _cwdMissing.value = prompt
    }
}
