// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * As long as this is shown, Android asks the owner of the phone for a fingerprint, a face, or what unlocks the screen.
 * [onAnswer] gets true if it was the owner. The Keystore does not rely on that: the phone tells it by itself.
 */
@Composable
fun AskOwner(title: String, onAnswer: (Boolean) -> Unit) {
    val answer by rememberUpdatedState(onAnswer)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) AskWithPrompt(title) { answer(it) }
    else AskWithActivity(title) { answer(it) }
}

@RequiresApi(Build.VERSION_CODES.R)
@Composable
private fun AskWithPrompt(title: String, onAnswer: (Boolean) -> Unit) {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val cancel = CancellationSignal()
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            // When the screen goes away, because the phone was turned for example, the next one asks again.
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = give(true)

            override fun onAuthenticationError(code: Int, message: CharSequence?) = give(false)

            private fun give(isOwner: Boolean) {
                if (!cancel.isCanceled) onAnswer(isOwner)
            }
        }
        BiometricPrompt.Builder(context).setTitle(title)
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .build().authenticate(cancel, context.mainExecutor, callback)
        onDispose { cancel.cancel() }
    }
}

/** Android 9 and 10 take a PIN only on a screen of their own. */
@Composable
private fun AskWithActivity(title: String, onAnswer: (Boolean) -> Unit) {
    val context = LocalContext.current
    var hasAsked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(StartActivityForResult()) {
        onAnswer(it.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(Unit) {
        if (hasAsked) return@LaunchedEffect
        hasAsked = true
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        @Suppress("DEPRECATION")
        val question = keyguard.createConfirmDeviceCredentialIntent(title, null)
        if (question == null) onAnswer(false) else launcher.launch(question)   // null: there is no screen lock any more
    }
}
