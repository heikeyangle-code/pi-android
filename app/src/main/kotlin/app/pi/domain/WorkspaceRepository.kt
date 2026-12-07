package app.pi.domain

import android.app.Application
import app.pi.runtime.WorkspaceStore
import java.io.File

/**
 * Domain repository encapsulating project/workspace directory CRUD and inspection
 * over [WorkspaceStore], cleanly decoupled from ViewModel lifecycle.
 */
class WorkspaceRepository(private val app: Application) {

    fun list(): List<WorkspaceStore.Entry> =
        WorkspaceStore.list(app)

    fun create(name: String? = null): WorkspaceStore.Create =
        WorkspaceStore.create(app, name)

    fun createInDirectory(parentDir: File, folderName: String): WorkspaceStore.Create =
        WorkspaceStore.createInDirectory(app, parentDir, folderName)

    fun registerDirectory(dir: File): WorkspaceStore.Create =
        WorkspaceStore.registerDirectory(app, dir)

    fun rename(name: String, label: String): WorkspaceStore.Rename =
        WorkspaceStore.rename(app, name, label)

    fun previewDelete(name: String): WorkspaceStore.Preview =
        WorkspaceStore.previewDelete(app, name)

    fun delete(confirmation: WorkspaceStore.DeleteConfirmation): WorkspaceStore.Delete =
        WorkspaceStore.delete(app, confirmation)
}
