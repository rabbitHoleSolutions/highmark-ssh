package com.questterm.ui.screens

import android.content.Context
import com.questterm.data.AuthMethod
import com.questterm.data.ConnectionHistoryStore
import com.questterm.data.ConnectionProfile
import com.questterm.session.SessionManager
import com.questterm.ssh.CachedConnection
import com.questterm.ssh.ConnectionCache
import com.questterm.ssh.CredentialEncryption
import com.questterm.ssh.SshConnectionManager
import com.questterm.ssh.AuthCancelledException
import com.questterm.ssh.InteractivePrompt
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuickConnectViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var sessionManager: SessionManager
    private lateinit var sshConnectionManager: SshConnectionManager
    private lateinit var connectionCache: ConnectionCache
    private lateinit var connectionHistory: ConnectionHistoryStore
    private lateinit var appContext: Context

    private lateinit var viewModel: QuickConnectViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        sessionManager = mockk(relaxed = true)
        sshConnectionManager = mockk(relaxed = true)
        connectionCache = mockk(relaxed = true) {
            every { load() } returns null
        }
        connectionHistory = mockk(relaxed = true) {
            every { getAllProfiles() } returns emptyList()
        }
        appContext = mockk(relaxed = true)

        viewModel = createViewModel()
    }

    private fun createViewModel(): QuickConnectViewModel {
        return QuickConnectViewModel(
            sessionManager = sessionManager,
            sshConnectionManager = sshConnectionManager,
            connectionCache = connectionCache,
            connectionHistory = connectionHistory,
            appContext = appContext,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    @Test
    fun defaultStateHasStandardDefaults() {
        val state = viewModel.uiState.value
        assertEquals("", state.host)
        assertEquals("22", state.port)
        assertEquals("", state.username)
        assertEquals("", state.password)
        assertEquals(AuthMethod.PASSWORD, state.authMethod)
        assertFalse(state.rememberPassword)
    }

    @Test
    fun initWithCachedConnectionPreFillsFields() {
        every { connectionCache.load() } returns CachedConnection(
            host = "cached.server.net",
            port = "2202",
            username = "cacheduser",
            password = "cachedpassword",
        )

        val vm = createViewModel()
        val state = vm.uiState.value
        assertEquals("cached.server.net", state.host)
        assertEquals("2202", state.port)
        assertEquals("cacheduser", state.username)
        assertEquals("cachedpassword", state.password)
    }

    @Test
    fun firstLaunchDemoPrefillKeepsSavedPasswordOnConnect() {
        mockkObject(CredentialEncryption)
        every { CredentialEncryption.decrypt("enc-bandit0") } returns "bandit0"
        val demo = ConnectionProfile(
            host = "bandit.labs.overthewire.org",
            port = 2220,
            username = "bandit0",
            authMethod = AuthMethod.PASSWORD,
            encryptedPassword = "enc-bandit0",
        )
        every { connectionHistory.getAllProfiles() } returns listOf(demo)

        val state = createViewModel().uiState.value

        assertEquals("bandit0", state.password)
        // Otherwise the first Connect saves the demo profile without its password.
        assertTrue(state.rememberPassword)
    }

    @Test
    fun updateHostWithPlainHostnameSetsHost() {
        viewModel.updateHost("myhost.example.com")
        val state = viewModel.uiState.value
        assertEquals("myhost.example.com", state.host)
        assertEquals("22", state.port)
        assertEquals("", state.username)
    }

    @Test
    fun updateHostWithUserAndHostParsesUsernameAndHost() {
        viewModel.updateHost("admin@myserver.net")
        val state = viewModel.uiState.value
        assertEquals("myserver.net", state.host)
        assertEquals("admin", state.username)
        assertEquals("22", state.port)
    }

    @Test
    fun updateHostWithHostAndPortParsesHostAndPort() {
        viewModel.updateHost("myserver.net:2222")
        val state = viewModel.uiState.value
        assertEquals("myserver.net", state.host)
        assertEquals("2222", state.port)
    }

    @Test
    fun updateHostWithFullConnectionStringParsesAllParts() {
        viewModel.updateHost("ubuntu@bastion.company.com:8022")
        val state = viewModel.uiState.value
        assertEquals("bastion.company.com", state.host)
        assertEquals("ubuntu", state.username)
        assertEquals("8022", state.port)
    }

    @Test
    fun updateUsernameAndPortAndPasswordUpdateStateDirectly() {
        viewModel.updateUsername("root")
        viewModel.updatePort("2200")
        viewModel.updatePassword("supersecret")

        val state = viewModel.uiState.value
        assertEquals("root", state.username)
        assertEquals("2200", state.port)
        assertEquals("supersecret", state.password)
    }

    @Test
    fun toggleRememberPasswordTogglesBoolean() {
        assertFalse(viewModel.uiState.value.rememberPassword)

        viewModel.toggleRememberPassword()
        assertTrue(viewModel.uiState.value.rememberPassword)

        viewModel.toggleRememberPassword()
        assertFalse(viewModel.uiState.value.rememberPassword)
    }

    @Test
    fun selectAuthMethodSwitchesBetweenPasswordAndKey() {
        assertEquals(AuthMethod.PASSWORD, viewModel.uiState.value.authMethod)

        viewModel.selectAuthMethod(AuthMethod.KEY)
        assertEquals(AuthMethod.KEY, viewModel.uiState.value.authMethod)

        viewModel.selectAuthMethod(AuthMethod.PASSWORD)
        assertEquals(AuthMethod.PASSWORD, viewModel.uiState.value.authMethod)
    }

    @Test
    fun selectProfilePopulatesFormFields() {
        val profile = ConnectionProfile(
            host = "prod.server.io",
            port = 2222,
            username = "deploy",
            encryptedPassword = null,
            authMethod = AuthMethod.PASSWORD,
        )

        viewModel.selectProfile(profile)

        val state = viewModel.uiState.value
        assertEquals("prod.server.io", state.host)
        assertEquals("2222", state.port)
        assertEquals("deploy", state.username)
        assertEquals(AuthMethod.PASSWORD, state.authMethod)
        assertFalse(state.rememberPassword)
    }

    @Test
    fun toggleFavoriteDelegatesToHistoryStoreAndReloads() {
        viewModel.toggleFavorite("profile-42")
        verify { connectionHistory.toggleFavorite("profile-42") }
        verify(atLeast = 2) { connectionHistory.getAllProfiles() }
    }

    @Test
    fun deleteProfileDelegatesToHistoryStoreAndReloads() {
        viewModel.deleteProfile("profile-42")
        verify { connectionHistory.deleteProfile("profile-42") }
        verify(atLeast = 2) { connectionHistory.getAllProfiles() }
    }

    @Test
    fun connectWithBlankHostOrUsernameShowsError() {
        viewModel.updateHost("")
        viewModel.updateUsername("")

        var onSuccessCalled = false
        viewModel.connect { onSuccessCalled = true }

        assertFalse(onSuccessCalled)
        assertEquals("Host and username are required", viewModel.uiState.value.error)
    }

    @Test
    fun acceptAndRejectHostKeyClearPrompt() {
        viewModel.acceptHostKey()
        assertNull(viewModel.uiState.value.hostKeyPrompt)

        viewModel.rejectHostKey()
        assertNull(viewModel.uiState.value.hostKeyPrompt)
    }

    // --- Prompts during login vs. the connect form being closed ---

    private val codePrompt = AuthPrompt(
        host = "example.com",
        name = "",
        instruction = "",
        prompts = listOf(InteractivePrompt("Verification code: ", echo = false)),
    )

    private val hostKeyPrompt = HostKeyPrompt("example.com", 22, "ssh-ed25519", "SHA256:abc", keyChanged = false)

    /** Runs [block] on a background thread, as sshlib does, and returns its result or exception. */
    private fun <T> onSshThread(block: () -> T): Pair<Thread, java.util.concurrent.atomic.AtomicReference<Result<T>?>> {
        val result = java.util.concurrent.atomic.AtomicReference<Result<T>?>(null)
        val thread = Thread { result.set(runCatching(block)) }.apply { start() }
        return thread to result
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    @Test
    fun authPromptIsShownAndAnsweredWhileFormIsVisible() {
        viewModel.onFormShown()
        val (thread, result) = onSshThread { viewModel.awaitAuthAnswers(codePrompt) }

        waitUntil { viewModel.uiState.value.authPrompt != null }
        viewModel.submitAuthPrompt(listOf("123456"))
        thread.join(5_000)

        assertEquals(listOf("123456"), result.get()!!.getOrThrow())
        assertNull(viewModel.uiState.value.authPrompt)
    }

    @Test
    fun cancelButtonReturnsNullWithoutThrowing() {
        viewModel.onFormShown()
        val (thread, result) = onSshThread { viewModel.awaitAuthAnswers(codePrompt) }

        waitUntil { viewModel.uiState.value.authPrompt != null }
        viewModel.cancelAuthPrompt()
        thread.join(5_000)

        assertNull(result.get()!!.getOrThrow())
    }

    @Test
    fun authPromptAfterFormWasClosedFailsFastInsteadOfBlocking() {
        viewModel.onFormShown()
        viewModel.onFormHidden()

        val error = runCatching { viewModel.awaitAuthAnswers(codePrompt) }.exceptionOrNull()

        assertTrue(error is AuthCancelledException)
        assertEquals(QuickConnectViewModel.FORM_CLOSED_AUTH, error!!.message)
        assertNull(viewModel.uiState.value.authPrompt) // nothing left to pop up when the form reopens
    }

    @Test
    fun closingTheFormReleasesAWaitingAuthPrompt() {
        viewModel.onFormShown()
        val (thread, result) = onSshThread { viewModel.awaitAuthAnswers(codePrompt) }

        waitUntil { viewModel.uiState.value.authPrompt != null }
        viewModel.onFormHidden()
        thread.join(5_000)

        assertFalse(thread.isAlive)
        assertEquals(QuickConnectViewModel.FORM_CLOSED_AUTH, result.get()!!.exceptionOrNull()?.message)
        assertNull(viewModel.uiState.value.authPrompt)
    }

    @Test
    fun hostKeyPromptAfterFormWasClosedFailsFast() {
        viewModel.onFormHidden()

        val error = runCatching { viewModel.awaitHostKeyDecision(hostKeyPrompt) }.exceptionOrNull()

        assertEquals(QuickConnectViewModel.FORM_CLOSED_HOST_KEY, error?.message)
        assertNull(viewModel.uiState.value.hostKeyPrompt)
    }

    @Test
    fun closingTheFormReleasesAWaitingHostKeyPrompt() {
        viewModel.onFormShown()
        val (thread, result) = onSshThread { viewModel.awaitHostKeyDecision(hostKeyPrompt) }

        waitUntil { viewModel.uiState.value.hostKeyPrompt != null }
        viewModel.onFormHidden()
        thread.join(5_000)

        assertFalse(thread.isAlive)
        assertEquals(QuickConnectViewModel.FORM_CLOSED_HOST_KEY, result.get()!!.exceptionOrNull()?.message)
    }

    @Test
    fun rejectingTheHostKeyWhileFormIsVisibleIsAPlainNo() {
        viewModel.onFormShown()
        val (thread, result) = onSshThread { viewModel.awaitHostKeyDecision(hostKeyPrompt) }

        waitUntil { viewModel.uiState.value.hostKeyPrompt != null }
        viewModel.rejectHostKey()
        thread.join(5_000)

        assertEquals(false, result.get()!!.getOrThrow())
    }
}
