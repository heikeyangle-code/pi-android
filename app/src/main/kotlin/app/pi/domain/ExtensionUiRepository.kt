package app.pi.domain

import app.pi.packages.PiProjectTrust
import app.pi.ui.extension.ExtensionDialogQueue
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Domain repository owning extension interactive dialog queue, dialog timeout
 * lifecycle, project trust prompt state, notice/composer-fill sequence counters,
 * and bash output stream buffer.
 */
class ExtensionUiRepository {

    internal val dialogs = ExtensionDialogQueue()
    internal var dialogTimeoutJob: Job? = null
    internal var armedDialogId: String? = null

    internal val _trustPrompt = MutableStateFlow<PiProjectTrust.State?>(null)
    val trustPrompt: StateFlow<PiProjectTrust.State?> = _trustPrompt.asStateFlow()

    internal var noticeSeq: Long = 0L
    internal var composerFillSeq: Long = 0L

    internal val bashStream = StringBuilder()
    internal var bashStreamTrimmed: Boolean = false
    internal var lastBashPublishAt: Long = 0L

    fun nextNoticeSeq(): Long = ++noticeSeq
    fun nextComposerFillSeq(): Long = ++composerFillSeq

    fun resetBashStream() {
        bashStream.setLength(0)
        lastBashPublishAt = 0L
        bashStreamTrimmed = false
    }
}
