package app.pagedrop.ui.onboarding

import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import app.pagedrop.data.KindleSettings
import app.pagedrop.transfer.discovery.KindleDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SetupViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val created = mutableListOf<SetupViewModel>()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        created.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun newVm(settings: KindleSettings, test: Result<Unit>, onTest: () -> Unit = {}) =
        SetupViewModel(settings, KindleDiscovery(ContextWrapper(null))).also {
            it.ioDispatcher = dispatcher
            it.connectionTest = { _, _, _, _ -> onTest(); test }
            it.hasPhoneKey = { false }
            created += it
        }

    @Test
    fun save_whenTestPasses_storesDetailsAndFinishes() = runTest(dispatcher) {
        val settings = KindleSettings()
        val vm = newVm(settings, Result.success(Unit))
        advanceUntilIdle()
        vm.updateHost("192.168.1.42")
        vm.updatePort("2222")

        vm.saveChecked()
        assertTrue(vm.state.value.isSaving)
        advanceUntilIdle()

        assertTrue(vm.state.value.saved)
        assertNull(vm.state.value.saveProblem)
        assertEquals("192.168.1.42", settings.host)
        assertEquals(2222, settings.port)
    }

    @Test
    fun save_whenTestFails_asksInsteadOfSaving() = runTest(dispatcher) {
        val settings = KindleSettings()
        val vm = newVm(settings, Result.failure(com.jcraft.jsch.JSchException("Auth fail")))
        advanceUntilIdle()
        vm.updateHost("192.168.1.42")

        vm.saveChecked()
        advanceUntilIdle()

        val problem = vm.state.value.saveProblem
        assertNotNull(problem)
        assertTrue(problem!!.title.contains("rejected the login"))
        assertFalse(vm.state.value.saved)
        assertEquals("", settings.host)
    }

    @Test
    fun saveAnyway_storesDetailsAfterAFailedTest() = runTest(dispatcher) {
        val settings = KindleSettings()
        val vm = newVm(settings, Result.failure(java.net.SocketTimeoutException("timeout")))
        advanceUntilIdle()
        vm.updateHost("10.0.0.5")
        vm.saveChecked()
        advanceUntilIdle()

        vm.saveAnyway()

        assertTrue(vm.state.value.saved)
        assertNull(vm.state.value.saveProblem)
        assertEquals("10.0.0.5", settings.host)
    }

    @Test
    fun fixIt_closesTheQuestionAndKeepsEditing() = runTest(dispatcher) {
        val settings = KindleSettings()
        val vm = newVm(settings, Result.failure(java.net.ConnectException("Connection refused")))
        advanceUntilIdle()
        vm.updateHost("10.0.0.5")
        vm.saveChecked()
        advanceUntilIdle()

        vm.fixIt()

        assertNull(vm.state.value.saveProblem)
        assertFalse(vm.state.value.saved)
        assertEquals("", settings.host)
        // The failure is still explained next to the fields.
        assertEquals(false, vm.state.value.testSuccess)
    }

    @Test
    fun save_afterASuccessfulTest_doesNotTestAgain() = runTest(dispatcher) {
        var tests = 0
        val vm = newVm(KindleSettings(), Result.success(Unit)) { tests++ }
        advanceUntilIdle()
        vm.updateHost("10.0.0.5")
        vm.testConnection()
        advanceUntilIdle()

        vm.saveChecked()
        advanceUntilIdle()

        assertEquals(1, tests)
        assertTrue(vm.state.value.saved)
    }

    @Test
    fun save_withoutAddress_doesNothing() = runTest(dispatcher) {
        var tests = 0
        val vm = newVm(KindleSettings(), Result.success(Unit)) { tests++ }
        advanceUntilIdle()
        vm.saveChecked()
        advanceUntilIdle()
        assertEquals(0, tests)
        assertFalse(vm.state.value.saved)
    }

    @Test
    fun scanFailure_isPlainEnglish() {
        assertFalse(SetupViewModel.SCAN_FAILED.contains("Exception"))
        assertTrue(NOTHING_FOUND_HELP.contains("client isolation"))
        assertTrue(NOTHING_FOUND_HELP.contains("screen"))
    }
}
