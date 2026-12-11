package com.questterm.ssh

import android.util.Log
import com.trilead.ssh2.Connection
import com.trilead.ssh2.InteractiveCallback

/**
 * Runs SSH user authentication over an already-connected [Connection].
 *
 * Before this existed the app made exactly one attempt (password OR public key)
 * and gave up if it didn't complete the login. That fails on servers that need
 * more than one step, for example:
 *
 *     AuthenticationMethods gssapi-with-mic publickey,keyboard-interactive
 *
 * There the key is accepted but the server answers "partial success, now do
 * keyboard-interactive" (a TOTP code via PAM). sshlib reports that as `false`,
 * so the app used to close the connection and blame the key.
 *
 * Now we loop: after each step, ask the server which methods can still continue
 * and try the next one we're able to do, until the login completes or nothing
 * is left. Each method is tried at most once per connection, which keeps the
 * loop finite and matches what a user expects from one press of Connect.
 *
 * GSSAPI (Kerberos) is not supported by sshlib, so on servers that offer it the
 * key + keyboard-interactive route is the one we take.
 */
object SshAuthenticator {

    private const val TAG = "SshAuthenticator"

    const val METHOD_PUBLICKEY = "publickey"
    const val METHOD_PASSWORD = "password"
    const val METHOD_KEYBOARD_INTERACTIVE = "keyboard-interactive"

    /** Outcome of [authenticate]. [message] is user-facing and set only on failure. */
    data class Result(val success: Boolean, val message: String? = null)

    /**
     * Authenticates [username] on [conn] using [auth], falling through to
     * keyboard-interactive (answered by [prompter]) when the server asks for it.
     *
     * @throws java.io.IOException on transport errors, or wrapping
     *   [AuthCancelledException] if the user cancelled a prompt
     */
    fun authenticate(
        conn: Connection,
        username: String,
        auth: SshAuth,
        prompter: InteractivePrompter?,
    ): Result {
        val tried = mutableListOf<String>()
        // Methods that the server accepted but that weren't enough on their own.
        val partiallyAccepted = mutableListOf<String>()
        // With password auth, PAM may ask for the password via keyboard-interactive
        // (`PasswordAuthentication no`). Answer that from the saved password, once,
        // so a wrong password then reaches the user instead of looping.
        var passwordAutoFilled = false

        while (!conn.isAuthenticationComplete) {
            // Sends the initial "none" request on first call; afterwards returns
            // what the last failure/partial-success reply said can continue.
            val remaining = conn.getRemainingAuthMethods(username)?.toSet().orEmpty()
            val method = nextMethod(auth, remaining, tried, prompter != null) ?: break
            tried += method
            Log.d(TAG, "Trying $method (server allows: ${remaining.joinToString()})")

            val ok = when (method) {
                METHOD_PUBLICKEY -> conn.authenticateWithPublicKey(username, (auth as SshAuth.PrivateKey).keyPair)
                METHOD_PASSWORD -> conn.authenticateWithPassword(username, (auth as SshAuth.Password).password)
                METHOD_KEYBOARD_INTERACTIVE -> conn.authenticateWithKeyboardInteractive(
                    username,
                    InteractiveCallback { name, instruction, numPrompts, promptTexts, echo ->
                        // Some PAM stacks send an informational round with no
                        // questions; it must still get an (empty) reply.
                        if (numPrompts == 0) return@InteractiveCallback emptyArray()
                        val prompts = (0 until numPrompts).map { InteractivePrompt(promptTexts[it], echo[it]) }

                        val savedPassword = (auth as? SshAuth.Password)?.password
                        if (savedPassword != null && !passwordAutoFilled && isPasswordRound(prompts)) {
                            passwordAutoFilled = true
                            return@InteractiveCallback arrayOf(savedPassword)
                        }

                        // No prompter (a password-only caller) means nobody can answer
                        // this question: treat it like the user cancelling.
                        val answers = prompter?.prompt(name.orEmpty(), instruction.orEmpty(), prompts)
                            ?: throw AuthCancelledException()
                        require(answers.size == numPrompts) { "Expected $numPrompts answers, got ${answers.size}" }
                        answers.toTypedArray()
                    },
                )
                else -> false
            }
            if (!ok && conn.isAuthenticationPartialSuccess) partiallyAccepted += method
        }

        if (conn.isAuthenticationComplete) return Result(success = true)

        val remaining = runCatching { conn.getRemainingAuthMethods(username)?.toList() }.getOrNull().orEmpty()
        Log.w(TAG, "Authentication failed for $username: tried=$tried partial=$partiallyAccepted remaining=$remaining")
        return Result(
            success = false,
            message = failureMessage(auth, tried, partiallyAccepted, remaining, canPrompt = prompter != null),
        )
    }

    /** Picks the next method to try, or null when there's nothing more we can do. */
    internal fun nextMethod(
        auth: SshAuth,
        remaining: Set<String>,
        tried: List<String>,
        canPrompt: Boolean,
    ): String? {
        val candidates = buildList {
            // The user's chosen credential always goes first.
            when (auth) {
                is SshAuth.PrivateKey -> add(METHOD_PUBLICKEY)
                is SshAuth.Password -> add(METHOD_PASSWORD)
            }
            // keyboard-interactive is useful with a prompter (second factor) or,
            // for password logins, to deliver the password through PAM.
            if (canPrompt || auth is SshAuth.Password) add(METHOD_KEYBOARD_INTERACTIVE)
        }
        return candidates.firstOrNull { it in remaining && it !in tried }
    }

    /** True for a round that is just "Password:" (one hidden prompt mentioning a password). */
    internal fun isPasswordRound(prompts: List<InteractivePrompt>): Boolean =
        prompts.size == 1 && !prompts[0].echo && prompts[0].text.contains("password", ignoreCase = true)

    /** A short, specific reason for the user. Explicit strings: R8 renames the SshAuth classes. */
    internal fun failureMessage(
        auth: SshAuth,
        tried: List<String>,
        partiallyAccepted: List<String>,
        remaining: List<String>,
        canPrompt: Boolean,
    ): String {
        val first = when (auth) {
            is SshAuth.PrivateKey -> METHOD_PUBLICKEY
            is SshAuth.Password -> METHOD_PASSWORD
        }
        return when {
            // The credential worked but the server wanted another step we couldn't satisfy.
            first in partiallyAccepted && METHOD_KEYBOARD_INTERACTIVE in tried ->
                "Authentication failed: ${describe(first)} accepted, but the verification code was rejected"
            first in partiallyAccepted ->
                "Authentication failed: ${describe(first)} accepted, but the server also requires: " +
                    remaining.joinToString().ifEmpty { "another method" }
            tried.isEmpty() ->
                "Authentication failed: the server doesn't accept ${describe(first)} login" +
                    if (remaining.isNotEmpty()) " (it allows: ${remaining.joinToString()})" else ""
            auth is SshAuth.PrivateKey ->
                "Authentication failed: is this key in ~/.ssh/authorized_keys on the server?"
            METHOD_KEYBOARD_INTERACTIVE in tried && canPrompt ->
                "Authentication failed: check the username, password and any verification code"
            else -> "Authentication failed: check the username and password"
        }
    }

    private fun describe(method: String) = when (method) {
        METHOD_PUBLICKEY -> "key"
        METHOD_PASSWORD -> "password"
        else -> method
    }
}
