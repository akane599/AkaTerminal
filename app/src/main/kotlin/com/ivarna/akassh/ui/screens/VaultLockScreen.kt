package com.ivarna.akassh.ui.screens

import android.os.Build
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.LockOpen
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaWordmark
import com.ivarna.akassh.ui.components.aka.MarkState
import com.ivarna.akassh.ui.components.aka.StatusMark
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme

/** All there is to see while the vault is locked. [errorMessage] says why the last unlock failed. */
@Composable
fun VaultLockScreen(
    errorMessage: String?,
    onUnlockRequested: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(AkaSpacing.xl),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AkaWordmark(animate = true)
            Spacer(Modifier.height(AkaSpacing.xl))
            Row(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
            ) {
                if (errorMessage != null) StatusMark(MarkState.FAILED)
                Text(
                    errorMessage ?: "Vault locked",
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (errorMessage != null) {
                        AkaTheme.inks.failed
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(Modifier.height(AkaSpacing.xxl))
            AkaButton(
                if (errorMessage != null) "Retry unlock" else "Unlock",
                icon = Icons.Sharp.LockOpen,
                onClick = onUnlockRequested,
            )
        }
    }
}

/**
 * What may unlock the app. Android 9 and 10 can't combine strong biometrics with the screen lock
 * (building the prompt throws), so any biometric will do there. No key depends on the strength: the
 * vault's Keystore key isn't bound to authentication.
 */
internal fun vaultAuthenticators(sdk: Int = Build.VERSION.SDK_INT): Int {
    val biometric = if (sdk == Build.VERSION_CODES.P || sdk == Build.VERSION_CODES.Q) {
        Authenticators.BIOMETRIC_WEAK
    } else {
        Authenticators.BIOMETRIC_STRONG
    }
    return biometric or Authenticators.DEVICE_CREDENTIAL
}

/**
 * Asks for a fingerprint, face or the screen lock. Call it on the main thread with [activity] started.
 * Exactly one of the callbacks follows, on the main thread; a finger that isn't recognised doesn't
 * end the prompt.
 */
fun authenticateWithDeviceCredential(
    activity: FragmentActivity,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
    title: String = "Unlock AkaSSH",
    subtitle: String = "Your hosts and keys are locked",
) {
    // The prompt would silently not appear.
    if (activity.isFinishing || activity.supportFragmentManager.isStateSaved) {
        onError("Couldn't show the unlock prompt")
        return
    }
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onError(
            when (errorCode) {
                BiometricPrompt.ERROR_USER_CANCELED,
                BiometricPrompt.ERROR_CANCELED,
                BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                -> "Unlock cancelled"

                BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL ->
                    "Set up a screen lock in Android settings to unlock"

                else -> errString.toString().ifBlank { "Couldn't unlock" }
            },
        )
    }
    val prompt = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setSubtitle(subtitle)
        .setAllowedAuthenticators(vaultAuthenticators())
        .build()
    BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback).authenticate(prompt)
}
