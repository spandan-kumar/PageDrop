package app.pagedrop.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pagedrop.data.DEFAULT_PORT
import app.pagedrop.data.KindleSettings
import app.pagedrop.transfer.discovery.DiscoveredDevice
import app.pagedrop.transfer.discovery.KindleDiscovery
import app.pagedrop.transfer.discovery.ScanEvent
import app.pagedrop.transfer.sftp.KindleSftpClient
import app.pagedrop.transfer.ssh.KindleSsh
import app.pagedrop.ui.connection.ConnectionHints
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class SetupViewModel @Inject constructor(
    private val kindleSettings: KindleSettings,
    private val discovery: KindleDiscovery
) : ViewModel() {

    data class SetupState(
        val host: String = "",
        val port: String = DEFAULT_PORT.toString(),
        val username: String = "root",
        val password: String = "",
        val isScanning: Boolean = false,
        val scanProgress: Float = 0f,
        val scanFinished: Boolean = false,
        val scanError: String? = null,
        val devices: List<DiscoveredDevice> = emptyList(),
        val isTesting: Boolean = false,
        val testSuccess: Boolean? = null,
        val testHint: ConnectionHints.Hint? = null,
        /** Save is testing the connection before it stores anything. */
        val isSaving: Boolean = false,
        /** Save's connection test failed: the screen asks "Save anyway" or "Fix it". */
        val saveProblem: ConnectionHints.Hint? = null,
        /** The settings are stored; the screen moves on. */
        val saved: Boolean = false,
    ) {
        val canSave get() = host.isNotBlank() && port.toIntOrNull() != null
    }

    private val _state = MutableStateFlow(
        SetupState(
            host = kindleSettings.host,
            port = kindleSettings.port.toString(),
            username = kindleSettings.username,
        )
    )
    val state: StateFlow<SetupState> = _state.asStateFlow()

    @Volatile private var passwordEdited = false

    /** Blocking work (Keystore) runs here; tests replace it with their test dispatcher. */
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    init {
        // Decrypting the saved password uses the Keystore, so it stays off the main thread. Declared above so it is
        // set before this launch runs; tests swap it before their dispatcher starts the coroutine.
        viewModelScope.launch {
            val saved = kotlinx.coroutines.withContext(ioDispatcher) { kindleSettings.password }
            if (!passwordEdited) _state.update { it.copy(password = saved) }
        }
    }

    private var scanJob: Job? = null

    /** SSH login check, replaceable in tests so no socket is opened. */
    internal var connectionTest: suspend (String, Int, String, String) -> Result<Unit> =
        { host, port, user, pass -> KindleSftpClient.testConnection(host, port, user, pass) }

    /** Whether this phone has a login key for the Kindle (changes the advice for a rejected login). */
    internal var hasPhoneKey: () -> Boolean = { runCatching { KindleSsh.clientKeyFingerprint() != null }.getOrDefault(false) }

    fun updateHost(value: String) = _state.update { it.copy(host = value.trim(), testSuccess = null, testHint = null) }
    fun updatePort(value: String) = _state.update { it.copy(port = value, testSuccess = null, testHint = null) }
    fun updateUsername(value: String) = _state.update { it.copy(username = value, testSuccess = null, testHint = null) }
    fun updatePassword(value: String) {
        passwordEdited = true
        _state.update { it.copy(password = value, testSuccess = null, testHint = null) }
    }

    fun findMyKindle() {
        if (scanJob?.isActive == true) return
        _state.update {
            it.copy(isScanning = true, scanProgress = 0f, scanFinished = false, scanError = null, devices = emptyList())
        }
        scanJob = viewModelScope.launch {
            if (discovery.localIpv4() == null) {
                _state.update {
                    it.copy(isScanning = false, scanError = "Connect this phone to Wi-Fi first, then try again.")
                }
                return@launch
            }
            try {
                discovery.scan().collect { event ->
                    when (event) {
                        is ScanEvent.Progress -> _state.update {
                            it.copy(scanProgress = if (event.total == 0) 0f else event.done / event.total.toFloat())
                        }
                        is ScanEvent.Found -> _state.update { s ->
                            val list = (s.devices + event.device)
                                .sortedWith(compareByDescending<DiscoveredDevice> { it.looksLikeKindle }.thenBy { it.host })
                            s.copy(devices = list)
                        }
                    }
                }
                _state.update { it.copy(isScanning = false, scanFinished = true, scanProgress = 1f) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(isScanning = false, scanError = SCAN_FAILED) }
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        _state.update { it.copy(isScanning = false) }
    }

    fun pick(device: DiscoveredDevice) {
        _state.update {
            it.copy(host = device.host, port = device.port.toString(), testSuccess = null, testHint = null)
        }
    }

    fun testConnection() {
        viewModelScope.launch {
            _state.update { it.copy(isTesting = true, testSuccess = null, testHint = null) }
            val hint = runTest()
            _state.update { it.copy(isTesting = false, testSuccess = hint == null, testHint = hint) }
        }
    }

    /** Runs the connection test on the typed details; null means it worked, else what went wrong. */
    private suspend fun runTest(): ConnectionHints.Hint? {
        val s = _state.value
        val port = s.port.toIntOrNull() ?: DEFAULT_PORT
        val result = connectionTest(s.host.trim(), port, s.username.ifBlank { "root" }, s.password)
        val error = result.exceptionOrNull() ?: return null
        val hasKey = withContext(ioDispatcher) { hasPhoneKey() }
        return ConnectionHints.explain(error, port, hasKey)
    }

    /**
     * Save: test the connection first. If it works the details are stored; if not, [SetupState.saveProblem]
     * explains why and the user picks [saveAnyway] or [fixIt]. A test that already passed on these details counts.
     */
    fun saveChecked() {
        val s = _state.value
        if (!s.canSave || s.isSaving) return
        if (s.testSuccess == true) {
            commit()
            return
        }
        _state.update { it.copy(isSaving = true, saveProblem = null) }
        viewModelScope.launch {
            val hint = runTest()
            if (hint == null) {
                _state.update { it.copy(isSaving = false, testSuccess = true, testHint = null) }
                commit()
            } else {
                _state.update { it.copy(isSaving = false, testSuccess = false, testHint = hint, saveProblem = hint) }
            }
        }
    }

    /** Store the details although the test failed (the Kindle may just be asleep). */
    fun saveAnyway() = commit()

    /** Close the "couldn't connect" question and let the user change the details. */
    fun fixIt() = _state.update { it.copy(saveProblem = null) }

    private fun commit() {
        save()
        _state.update { it.copy(saveProblem = null, saved = true) }
    }

    internal fun save() {
        val s = _state.value
        kindleSettings.host = s.host.trim()
        kindleSettings.port = s.port.toIntOrNull() ?: DEFAULT_PORT
        kindleSettings.username = s.username.ifBlank { "root" }
        kindleSettings.password = s.password
        kindleSettings.setupSkipped = false
    }

    fun skip() {
        kindleSettings.setupSkipped = true
    }

    override fun onCleared() {
        scanJob?.cancel()
    }

    internal companion object {
        const val SCAN_FAILED = "Couldn't finish looking for your Kindle. Check this phone is on Wi-Fi and try again, or type the address below."
    }
}
