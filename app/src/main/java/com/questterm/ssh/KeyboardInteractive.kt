package com.questterm.ssh

/**
 * Support types for SSH "keyboard-interactive" authentication (RFC 4256).
 *
 * Servers use keyboard-interactive to ask the user arbitrary questions during
 * login, typically through PAM. The common case is a second factor after a key:
 *
 *     AuthenticationMethods publickey,keyboard-interactive
 *
 * where PAM (e.g. google-authenticator) asks for a TOTP "Verification code:".
 * It is also how many servers ask for a password when `PasswordAuthentication no`
 * is set, since PAM then only sees passwords through keyboard-interactive.
 */

/** One question the server wants answered. [echo] false means hide the input (a secret). */
data class InteractivePrompt(val text: String, val echo: Boolean)

/**
 * Asks the user to answer a round of keyboard-interactive prompts.
 *
 * Called on the SSH I/O thread, and expected to BLOCK until the user answers:
 * the login can't continue until it has the replies. Implementations hand the
 * prompts to the UI and wait (see QuickConnectViewModel).
 */
fun interface InteractivePrompter {
    /**
     * @param name short title the server sent for this round (often empty)
     * @param instruction longer text the server sent for this round (often empty)
     * @param prompts the questions, in order; never empty
     * @return one answer per prompt, in the same order, or null if the user cancelled
     */
    fun prompt(name: String, instruction: String, prompts: List<InteractivePrompt>): List<String>?
}

/**
 * Thrown from inside an sshlib callback (keyboard-interactive or host key) when
 * the login is cancelled. sshlib wraps callback exceptions in an IOException,
 * so look for this in the cause chain (see [authCancelledMessage]).
 * [message] is user-facing.
 */
class AuthCancelledException(message: String = "Login cancelled") : Exception(message)

/** True if [this] or anything in its cause chain is an [AuthCancelledException]. */
fun Throwable.isAuthCancelled(): Boolean = authCancelledMessage() != null

/** The user-facing message of the [AuthCancelledException] in [this]'s cause chain, if any. */
fun Throwable.authCancelledMessage(): String? =
    generateSequence(this) { it.cause }.filterIsInstance<AuthCancelledException>().firstOrNull()?.message
