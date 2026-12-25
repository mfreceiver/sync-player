package cn.vectory.syncplayer.security

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.withResumed
import cn.vectory.syncplayer.R
import kotlinx.coroutines.delay

@Composable
fun LockScreenOverlay(
    appLockManager: AppLockManager,
    biometricAuthManager: BiometricAuthManager
) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity ?: return

    var showRetry by rememberSaveable { mutableStateOf(false) }
    var failCount by rememberSaveable { mutableIntStateOf(0) }
    var isCooldown by rememberSaveable { mutableStateOf(false) }
    var cooldownRemaining by rememberSaveable { mutableIntStateOf(0) }

    // Callback shared between initial auth and retry button
    val onAuthError: () -> Unit = {
        showRetry = true
        failCount++
        if (failCount >= 5 && !isCooldown) {
            isCooldown = true
            cooldownRemaining = 30
        }
    }

    // Cooldown countdown timer — runs only when isCooldown is true
    LaunchedEffect(isCooldown) {
        if (isCooldown) {
            var remaining = if (cooldownRemaining > 0) cooldownRemaining else 30
            while (remaining > 0) {
                cooldownRemaining = remaining
                delay(1000L)
                remaining--
            }
            cooldownRemaining = 0
            failCount = 0
            isCooldown = false
            showRetry = false
            if (biometricAuthManager.canAuthenticate()) {
                activity.lifecycle.withResumed {
                    biometricAuthManager.authenticate(
                        activity = activity,
                        onSuccess = { appLockManager.unlock() },
                        onCancelled = { showRetry = true },
                        onError = onAuthError
                    )
                }
            }
        }
    }

    // Auto-trigger authentication on first composition (skip during cooldown)
    LaunchedEffect(Unit) {
        if (!isCooldown && biometricAuthManager.canAuthenticate()) {
            activity.lifecycle.withResumed {
                biometricAuthManager.authenticate(
                    activity = activity,
                    onSuccess = { appLockManager.unlock() },
                    onCancelled = { showRetry = true },
                    onError = onAuthError
                )
            }
        }
    }

    BackHandler(enabled = true) { /* Block back gesture */ }

    val canAuthenticateNow = biometricAuthManager.canAuthenticate()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // AND-056: the lock must consume all pointer input — a plain Box is not a
            // hit target, so without this barrier touches fall through to AppNavHost
            // (item clicks, player gestures, long-press menus) while visually locked.
            // Main-pass children (the verify button below) still receive their own
            // events first, so the button keeps working.
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                        if (event.changes.none { it.pressed }) break
                    }
                }
            }
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.lock_app_locked),
                style = MaterialTheme.typography.headlineMedium
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(
                    if (canAuthenticateNow) R.string.lock_verify_prompt
                    else R.string.settings_no_auth
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            // AND-066: with no enrolled authenticator the overlay used to be a dead end
            // (auto-auth skipped, retry button unreachable). Surface an escape path —
            // a deep link to system security settings — so the user can re-enroll.
            if (!canAuthenticateNow) {
                Spacer(Modifier.height(24.dp))
                Button(onClick = {
                    try {
                        context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                    } catch (_: ActivityNotFoundException) {
                        // This device provides no system security settings entry.
                    }
                }) {
                    Text(stringResource(R.string.lock_open_security_settings))
                }
            }
            if (showRetry || isCooldown) {
                Spacer(Modifier.height(24.dp))
                Button(
                    enabled = !isCooldown,
                    onClick = {
                        if (isCooldown) return@Button
                        showRetry = false
                        biometricAuthManager.authenticate(
                            activity = activity,
                            onSuccess = { appLockManager.unlock() },
                            onCancelled = { showRetry = true },
                            onError = onAuthError
                        )
                    }
                ) {
                    Text(stringResource(R.string.lock_verify))
                }
                if (isCooldown) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.lock_cooldown, cooldownRemaining),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
