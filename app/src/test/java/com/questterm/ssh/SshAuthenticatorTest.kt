package com.questterm.ssh

import com.trilead.ssh2.Connection
import com.trilead.ssh2.InteractiveCallback
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair

/**
 * Tests for [SshAuthenticator]: the multi-step login loop, driven against a
 * mocked sshlib [Connection] that plays the part of an sshd with a given
 * `AuthenticationMethods` setting.
 */
class SshAuthenticatorTest {

    private val keyPair = mockk<KeyPair>()
    private val keyAuth = SshAuth.PrivateKey(keyPair)
    private val passwordAuth = SshAuth.Password("hunter2")

    /**
     * A fake server. [remaining] is what getRemainingAuthMethods returns, updated
     * by the auth calls below as a real server's replies would.
     */
    private class FakeServer {
        var complete = false
        var partial = false
        var remaining = arrayOf<String>()
        val conn = mockk<Connection>(relaxed = true).also { c ->
            every { c.isAuthenticationComplete } answers { complete }
            every { c.isAuthenticationPartialSuccess } answers { partial }
            every { c.getRemainingAuthMethods(any()) } answers { remaining }
        }
    }

    // --- `AuthenticationMethods publickey,keyboard-interactive` (the TOTP case) ---

    private fun keyThenTotpServer(expectedCode: String): Pair<FakeServer, MutableList<List<InteractivePrompt>>> {
        val server = FakeServer()
        val asked = mutableListOf<List<InteractivePrompt>>()
        server.remaining = arrayOf("publickey", "gssapi-with-mic")
        every { server.conn.authenticateWithPublicKey(any(), any<KeyPair>()) } answers {
            // Key accepted, but only partially: TOTP still needed.
            server.partial = true
            server.remaining = arrayOf("keyboard-interactive")
            false
        }
        val cb = slot<InteractiveCallback>()
        every { server.conn.authenticateWithKeyboardInteractive(any(), capture(cb)) } answers {
            val reply = cb.captured.replyToChallenge("", "", 1, arrayOf("Verification code: "), booleanArrayOf(false))
            asked += listOf(InteractivePrompt("Verification code: ", false))
            server.partial = false
            server.complete = reply.single() == expectedCode
            server.complete
        }
        return server to asked
    }

    @Test
    fun `key then TOTP completes when the right code is entered`() {
        val (server, asked) = keyThenTotpServer("123456")

        val result = SshAuthenticator.authenticate(server.conn, "me", keyAuth) { _, _, _ -> listOf("123456") }

        assertTrue(result.success)
        assertEquals(1, asked.size)
    }

    @Test
    fun `key accepted but wrong code says the code was rejected, not the key`() {
        val (server, _) = keyThenTotpServer("123456")

        val result = SshAuthenticator.authenticate(server.conn, "me", keyAuth) { _, _, _ -> listOf("000000") }

        assertFalse(result.success)
        assertTrue(result.message!!, result.message!!.contains("verification code was rejected"))
    }

    @Test
    fun `cancelling the code prompt surfaces as AuthCancelledException`() {
        val (server, _) = keyThenTotpServer("123456")

        val error = runCatching {
            SshAuthenticator.authenticate(server.conn, "me", keyAuth) { _, _, _ -> null }
        }.exceptionOrNull()

        assertTrue(error?.isAuthCancelled() == true)
    }

    @Test
    fun `without a prompter the key's partial success is explained`() {
        val (server, _) = keyThenTotpServer("123456")

        val result = SshAuthenticator.authenticate(server.conn, "me", keyAuth, prompter = null)

        assertFalse(result.success)
        assertTrue(result.message!!, result.message!!.contains("also requires: keyboard-interactive"))
        verify(exactly = 0) { server.conn.authenticateWithKeyboardInteractive(any(), any<InteractiveCallback>()) }
    }

    // --- single-step servers keep working as before ---

    @Test
    fun `plain key login is a single step`() {
        val server = FakeServer()
        server.remaining = arrayOf("publickey", "password")
        every { server.conn.authenticateWithPublicKey(any(), any<KeyPair>()) } answers { server.complete = true; true }

        val result = SshAuthenticator.authenticate(server.conn, "me", keyAuth) { _, _, _ -> error("should not prompt") }

        assertTrue(result.success)
    }

    @Test
    fun `rejected key keeps the authorized_keys hint`() {
        val server = FakeServer()
        server.remaining = arrayOf("publickey")
        every { server.conn.authenticateWithPublicKey(any(), any<KeyPair>()) } returns false

        val result = SshAuthenticator.authenticate(server.conn, "me", keyAuth) { _, _, _ -> null }

        assertFalse(result.success)
        assertTrue(result.message!!.contains("authorized_keys"))
    }

    // --- `PasswordAuthentication no`: the password goes through PAM instead ---

    @Test
    fun `password is answered automatically over keyboard-interactive, then the code is asked`() {
        val server = FakeServer()
        server.remaining = arrayOf("publickey", "keyboard-interactive") // no "password"
        val cb = slot<InteractiveCallback>()
        every { server.conn.authenticateWithKeyboardInteractive(any(), capture(cb)) } answers {
            val pw = cb.captured.replyToChallenge("", "", 1, arrayOf("Password: "), booleanArrayOf(false))
            val code = cb.captured.replyToChallenge("", "", 1, arrayOf("Verification code: "), booleanArrayOf(false))
            server.complete = pw.single() == "hunter2" && code.single() == "654321"
            server.complete
        }
        val asked = mutableListOf<String>()

        val result = SshAuthenticator.authenticate(server.conn, "me", passwordAuth) { _, _, prompts ->
            asked += prompts.map { it.text }
            listOf("654321")
        }

        assertTrue(result.success)
        assertEquals(listOf("Verification code: "), asked) // the password was never shown to the user
        verify(exactly = 0) { server.conn.authenticateWithPassword(any(), any()) }
    }

    @Test
    fun `empty informational round gets an empty reply without prompting`() {
        val server = FakeServer()
        server.remaining = arrayOf("keyboard-interactive")
        val cb = slot<InteractiveCallback>()
        every { server.conn.authenticateWithKeyboardInteractive(any(), capture(cb)) } answers {
            val reply = cb.captured.replyToChallenge("", "Welcome", 0, arrayOf(), booleanArrayOf())
            server.complete = reply.isEmpty()
            server.complete
        }

        val result = SshAuthenticator.authenticate(server.conn, "me", passwordAuth) { _, _, _ -> error("should not prompt") }

        assertTrue(result.success)
    }

    @Test
    fun `server that doesn't offer the chosen method says what it allows`() {
        val server = FakeServer()
        server.remaining = arrayOf("password")

        val result = SshAuthenticator.authenticate(server.conn, "me", keyAuth) { _, _, _ -> null }

        assertFalse(result.success)
        assertEquals("Authentication failed: the server doesn't accept key login (it allows: password)", result.message)
    }

    // --- helpers ---

    @Test
    fun `nextMethod never repeats a method and only uses keyboard-interactive when it can`() {
        val all = setOf("publickey", "password", "keyboard-interactive")
        assertEquals("publickey", SshAuthenticator.nextMethod(keyAuth, all, emptyList(), canPrompt = true))
        assertEquals("keyboard-interactive", SshAuthenticator.nextMethod(keyAuth, all, listOf("publickey"), canPrompt = true))
        assertNull(SshAuthenticator.nextMethod(keyAuth, all, listOf("publickey"), canPrompt = false))
        assertNull(SshAuthenticator.nextMethod(keyAuth, all, listOf("publickey", "keyboard-interactive"), canPrompt = true))
    }

    @Test
    fun `isPasswordRound only matches a single hidden password prompt`() {
        assertTrue(SshAuthenticator.isPasswordRound(listOf(InteractivePrompt("Password: ", false))))
        assertFalse(SshAuthenticator.isPasswordRound(listOf(InteractivePrompt("Verification code: ", false))))
        assertFalse(SshAuthenticator.isPasswordRound(listOf(InteractivePrompt("Password: ", true))))
    }
}
