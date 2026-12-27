package io.authika.android.compose

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.authika.android.core.AuthikaClient
import io.authika.android.core.Notice
import io.authika.android.core.SessionState
import kotlinx.coroutines.launch

/**
 * Shows [content] for a signed-in user and a [SignInPanel] otherwise.
 *
 * Restores a stored session once and checks the session each time the app returns to the foreground. It
 * only decides what is displayed. Every API must check access itself.
 */
@Composable
public fun AuthikaGate(
    client: AuthikaClient,
    modifier: Modifier = Modifier,
    content: @Composable (SessionState.SignedIn) -> Unit,
) {
    val state by client.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    LaunchedEffect(client) { client.restore() }
    LifecycleResumeEffect(client) {
        val check = if (client.state.value is SessionState.SignedIn) scope.launch { client.check() } else null
        onPauseOrDispose { check?.cancel() }
    }
    when (val current = state) {
        is SessionState.SignedIn -> content(current)
        else -> SignInPanel(
            state = current,
            onSignIn = { scope.launch { client.signIn() } },
            onRetry = { scope.launch { client.restore() } },
            onSignOut = { scope.launch { client.signOut() } },
            modifier = modifier,
        )
    }
}

/** What to show while nobody is signed in. Changes of the message are announced by screen readers. */
@Composable
public fun SignInPanel(
    state: SessionState,
    onSignIn: () -> Unit,
    onRetry: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // The text next to it says the same.
        if (state is SessionState.Loading || state is SessionState.SigningIn) {
            CircularProgressIndicator(Modifier.clearAndSetSemantics {})
        }
        Text(
            message(state)?.let { stringResource(it) }.orEmpty(),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        when (state) {
            is SessionState.SignedOut -> {
                Button(onSignIn) { Text(stringResource(R.string.authika_sign_in)) }
                if (state.notice == Notice.STORAGE_UNAVAILABLE) {
                    TextButton(onRetry) { Text(stringResource(R.string.authika_try_again)) }
                }
            }
            SessionState.Unreachable -> {
                Button(onRetry) { Text(stringResource(R.string.authika_try_again)) }
                TextButton(onSignOut) { Text(stringResource(R.string.authika_sign_out)) }
            }
            else -> Unit
        }
    }
}

/** Names the signed-in user and offers to sign out. */
@Composable
public fun SessionBar(state: SessionState.SignedIn, onSignOut: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.authika_signed_in_as, state.subject))
            if (!state.remembered) {
                Text(stringResource(R.string.authika_not_remembered), style = MaterialTheme.typography.bodySmall)
            }
        }
        TextButton(onSignOut) { Text(stringResource(R.string.authika_sign_out)) }
    }
}

@StringRes
private fun message(state: SessionState): Int? = when (state) {
    SessionState.Loading -> R.string.authika_loading
    SessionState.SigningIn -> R.string.authika_signing_in
    SessionState.Unreachable -> R.string.authika_unreachable
    is SessionState.SignedIn -> null
    is SessionState.SignedOut -> when (state.notice) {
        null -> null
        Notice.CANCELLED -> R.string.authika_cancelled
        Notice.TIMED_OUT -> R.string.authika_timed_out
        Notice.REJECTED -> R.string.authika_rejected
        Notice.NO_BROWSER -> R.string.authika_no_browser
        Notice.ISSUER_UNAVAILABLE -> R.string.authika_issuer_unavailable
        Notice.STORAGE_UNAVAILABLE -> R.string.authika_storage_unavailable
        Notice.SESSION_ENDED -> R.string.authika_session_ended
        Notice.SIGN_OUT_UNCONFIRMED -> R.string.authika_sign_out_unconfirmed
    }
}
