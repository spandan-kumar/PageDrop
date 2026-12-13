package app.pagedrop.ui.shell

import androidx.lifecycle.ViewModel
import app.pagedrop.data.KindleSettings
import app.pagedrop.share.PendingSharedFile
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class ShellViewModel @Inject constructor(
    private val kindleSettings: KindleSettings,
    pendingSharedFile: PendingSharedFile,
) : ViewModel() {
    /** True while something shared to PageDrop waits for the Library (a file, several files or a note). */
    val pendingLibraryShare = pendingSharedFile.forLibrary

    /** A web link shared to PageDrop, waiting for Send article. */
    val pendingSharedLink = pendingSharedFile.link

    /** First run: no Kindle configured and the user has not chosen "Set up later". */
    val needsFirstRunSetup: Boolean
        get() = !kindleSettings.isConfigured && !kindleSettings.setupSkipped
}
