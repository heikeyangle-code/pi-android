package app.pi.domain

import android.net.Uri
import app.pi.session.SessionSummary
import java.io.File

/**
 * Action to resume or fork a session whose original workspace directory no longer exists on disk.
 */
sealed interface CwdMissingAction {
    data class Switch(val summary: SessionSummary, val guestPath: String) : CwdMissingAction
    data class Import(val stagedFile: File?, val guestPath: String, val displayName: String) : CwdMissingAction
}

/**
 * Prompt state displayed globally when opening/importing a session whose recorded cwd is missing.
 */
data class CwdMissingPrompt(
    val reason: String,
    val issue: String?,
    val action: CwdMissingAction,
)

/**
 * System share intent payload queued for consumption by the Chat composer.
 */
data class IncomingShare(
    val id: Long,
    val text: String?,
    val uris: List<Uri>,
)
