package com.questterm.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.questterm.ssh.InteractivePrompt
import com.questterm.ui.screens.AuthPrompt

/**
 * Asks the user the server's keyboard-interactive questions during login,
 * typically a TOTP "Verification code:" after the key was accepted.
 *
 * One field per prompt. Hidden prompts (echo off) are masked. Prompts that look
 * like a one-time code get the numeric keyboard, which is much easier to hit
 * on the Quest than the full keyboard. Answers go straight to the server and
 * are never stored.
 */
@Composable
fun AuthPromptDialog(
    prompt: AuthPrompt,
    onSubmit: (List<String>) -> Unit,
    onCancel: () -> Unit,
) {
    // Keyed on the prompt: a second round (e.g. a retry) starts with empty fields.
    val answers = remember(prompt) { mutableStateListOf(*Array(prompt.prompts.size) { "" }) }
    val firstField = remember(prompt) { FocusRequester() }
    val submit = { onSubmit(answers.toList()) }

    LaunchedEffect(prompt) {
        // Put the cursor in the first field so the keyboard comes up right away.
        runCatching { firstField.requestFocus() }
    }

    AlertDialog(
        // Not dismissable by tapping outside: that would silently cancel the login.
        onDismissRequest = {},
        title = { Text(prompt.name.ifBlank { "Login to ${prompt.host}" }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (prompt.instruction.isNotBlank()) {
                    Text(prompt.instruction, style = MaterialTheme.typography.bodyMedium)
                }
                prompt.prompts.forEachIndexed { i, p ->
                    val isLast = i == prompt.prompts.lastIndex
                    OutlinedTextField(
                        value = answers[i],
                        onValueChange = { answers[i] = it },
                        label = { Text(p.text.trim().trimEnd(':')) },
                        singleLine = true,
                        visualTransformation =
                            if (p.echo) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = keyboardTypeFor(p),
                            imeAction = if (isLast) ImeAction.Done else ImeAction.Next,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { if (i == 0) it.focusRequester(firstField) else it },
                    )
                }
            }
        },
        confirmButton = { Button(onClick = submit) { Text("Continue") } },
        dismissButton = { OutlinedButton(onClick = onCancel) { Text("Cancel") } },
    )
}

/** Words servers/PAM modules use for one-time codes (google-authenticator, oath, duo, ...). */
private val CODE_WORDS = listOf("code", "otp", "token", "verification", "one-time", "2fa", "totp")

internal fun looksLikeOneTimeCode(prompt: InteractivePrompt): Boolean {
    val text = prompt.text.lowercase()
    return "password" !in text && CODE_WORDS.any { it in text }
}

private fun keyboardTypeFor(prompt: InteractivePrompt): KeyboardType = when {
    looksLikeOneTimeCode(prompt) -> KeyboardType.NumberPassword
    !prompt.echo -> KeyboardType.Password
    else -> KeyboardType.Text
}
