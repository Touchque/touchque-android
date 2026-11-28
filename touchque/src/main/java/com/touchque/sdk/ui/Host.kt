package com.touchque.sdk.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.touchque.sdk.OfflineCodeGenerator
import com.touchque.sdk.Touchque
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.TouchqueOfflineCode
import com.touchque.sdk.TouchqueReconfirmation
import com.touchque.sdk.TouchqueRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Wrap your app's content once: Touchque requests and "Was this you?"
 * questions show over it, full screen, in your brand.
 *
 * ```
 * setContent { TouchqueApprovalHost(theme) { YourApp() } }
 * ```
 */
@Composable
fun TouchqueApprovalHost(theme: TouchqueTheme = TouchqueTheme(), content: @Composable () -> Unit) {
    val requests by Touchque.requests.collectAsState()
    val due by Touchque.dueReconfirmation.collectAsState()
    val enrollment by Touchque.enrollment.collectAsState()
    // Kept until its screen closes: an answered request leaves `requests` at once, before its result shows.
    var shown by remember { mutableStateOf<TouchqueRequest?>(null) }
    // The same for "Was this you?": an answered item stays on screen for its confirmation.
    var reconfirming by remember { mutableStateOf<TouchqueReconfirmation?>(null) }
    LaunchedEffect(requests, shown, enrollment) {
        if (enrollment == null) shown = null
        else if (shown == null) shown = requests.firstOrNull { !it.isExpired }
    }
    LaunchedEffect(due, shown, reconfirming, enrollment) {
        val current = reconfirming
        reconfirming = when {
            shown != null || enrollment == null -> null // a request comes first
            current == null || current.requestId == due?.requestId -> due
            // Answered (no longer pending): its confirmation stays until Close.
            Touchque.pendingReconfirmations().none { it.requestId == current.requestId } -> current
            else -> due // postponed
        }
    }
    content()
    val active = shown
    val item = reconfirming
    if (active != null) {
        Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false, dismissOnClickOutside = false)) {
            key(active.id) { TouchqueApprovalScreen(active, theme) { shown = null } }
        }
    } else if (item != null) {
        Dialog(
            onDismissRequest = {
                // Back on the question asks again later; on the confirmation it only closes.
                if (Touchque.pendingReconfirmations().any { it.requestId == item.requestId }) Touchque.postponeReconfirmation()
                reconfirming = null
            },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            TouchqueReconfirmScreen(item, theme) { reconfirming = null }
        }
    }
}

/** "Was this you?" after an approval given during a call (Second Thought). */
@Composable
fun TouchqueReconfirmScreen(item: TouchqueReconfirmation, theme: TouchqueTheme = TouchqueTheme(), onFinished: () -> Unit = {}) {
    val s = theme.strings
    val activity = LocalContext.current.fragmentActivity()
    val scope = rememberCoroutineScope()
    // Per item: the next one due must not open on the last one's answer.
    var working by remember(item.requestId) { mutableStateOf(false) }
    var done by remember(item.requestId) { mutableStateOf<Boolean?>(null) }
    var error by remember(item.requestId) { mutableStateOf<String?>(null) }
    val enrollment by Touchque.enrollment.collectAsState()
    val accent = theme.accentFor(enrollment?.brandColor)
    val name = theme.displayName ?: item.companyName

    fun answer(yes: Boolean) {
        val host = activity ?: return
        working = true
        error = null
        scope.launch {
            try {
                Touchque.reconfirm(host, item, yes)
                done = yes
            } catch (e: TouchqueException) {
                if (e.code != "authentication_cancelled") error = e.message
            } finally {
                working = false
            }
        }
    }

    Column(
        Modifier.fillMaxSize().background(theme.background).padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(s.reconfirmTitle, color = theme.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Text(
            when (done) {
                null -> s.reconfirmBody.fill(item.title, s.reconfirmSituation[item.situation] ?: item.situation)
                true -> s.reconfirmDoneYes
                false -> s.reconfirmDoneNo.fill(name)
            },
            color = theme.secondaryText, textAlign = TextAlign.Center,
        )
        error?.let { Text(it, color = theme.danger, fontSize = 13.sp, textAlign = TextAlign.Center) }
        if (done == null) {
            Button(
                onClick = { answer(true) }, enabled = !working, shape = RoundedCornerShape(theme.cornerRadius),
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = theme.onAccent),
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) { Text(s.reconfirmYes, fontWeight = FontWeight.SemiBold) }
            Button(
                onClick = { answer(false) }, enabled = !working, shape = RoundedCornerShape(theme.cornerRadius),
                colors = ButtonDefaults.buttonColors(containerColor = theme.danger.copy(alpha = 0.1f), contentColor = theme.danger),
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) { Text(s.reconfirmNo, fontWeight = FontWeight.SemiBold) }
            TextButton(onClick = { Touchque.postponeReconfirmation(); onFinished() }) { Text(s.reconfirmLater, color = theme.secondaryText) }
        } else {
            TextButton(onClick = onFinished) { Text(s.close, color = accent) }
        }
        Attribution(theme)
    }
}

/** The time-based offline code, for when the phone has no connection. One prompt per visit. */
@Composable
fun TouchqueOfflineCodeScreen(theme: TouchqueTheme = TouchqueTheme()) {
    val s = theme.strings
    val activity = LocalContext.current.fragmentActivity()
    val scope = rememberCoroutineScope()
    var generator by remember { mutableStateOf<OfflineCodeGenerator?>(null) }
    var code by remember { mutableStateOf<TouchqueOfflineCode?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val enrollment by Touchque.enrollment.collectAsState()
    LaunchedEffect(generator) {
        while (generator != null) {
            val current = code
            if (current == null || System.currentTimeMillis() >= current.validUntilMs) code = generator?.code()
            delay(1000)
        }
    }
    Column(
        Modifier.fillMaxSize().background(theme.background).padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(s.offlineTitle, color = theme.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        val current = code
        if (current != null) {
            Text(current.formatted, color = theme.text, fontSize = 40.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("touchque-offline-code"))
            Text(s.offlineBody, color = theme.secondaryText, textAlign = TextAlign.Center)
            current.clockSkewMs?.takeIf { kotlin.math.abs(it) > 90_000 }?.let {
                Text(s.offlineClockOff.fill((kotlin.math.abs(it) / 60_000).toString()), color = theme.warning, textAlign = TextAlign.Center, fontSize = 13.sp)
            }
        } else {
            Button(
                onClick = {
                    val host = activity ?: return@Button
                    scope.launch {
                        try {
                            generator = Touchque.offlineCodeGenerator(host)
                            error = null
                        } catch (e: TouchqueException) {
                            if (e.code != "authentication_cancelled") error = e.message
                        }
                    }
                },
                shape = RoundedCornerShape(theme.cornerRadius),
                colors = ButtonDefaults.buttonColors(containerColor = theme.accentFor(enrollment?.brandColor), contentColor = theme.onAccent),
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            ) { Text(s.offlineShow, fontWeight = FontWeight.SemiBold) }
        }
        error?.let { Text(it, color = theme.danger, fontSize = 13.sp) }
        Attribution(theme)
    }
}
