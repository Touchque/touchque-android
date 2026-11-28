package com.touchque.sdk.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import com.touchque.sdk.Touchque
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.TouchqueOutcome
import com.touchque.sdk.TouchqueRejectReason
import com.touchque.sdk.TouchqueRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun Context.fragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.fragmentActivity()
    else -> null
}

private sealed class Phase {
    object Asking : Phase()
    object Working : Phase()
    data class Error(val message: String) : Phase()
    data class Done(val outcome: TouchqueOutcome) : Phase()
}

/**
 * The drop-in approval screen: who asks and what (the details exactly as
 * signed), from where, a fake-site warning (approve disabled), a call
 * warning, risk reasons, number matching, a code to type back, then
 * BiometricPrompt. Needs a FragmentActivity (AppCompatActivity) host.
 */
@Composable
fun TouchqueApprovalScreen(
    request: TouchqueRequest,
    theme: TouchqueTheme = TouchqueTheme(),
    onFinished: (TouchqueOutcome) -> Unit = {},
) {
    val requests by Touchque.requests.collectAsState()
    val onCall by Touchque.onCall.collectAsState()
    val live = requests.firstOrNull { it.id == request.id } ?: request
    val s = theme.strings
    val accent = theme.accentFor(live.brandColor)
    val name = theme.displayName ?: live.companyName.ifEmpty { "Your app" }
    val activity = LocalContext.current.fragmentActivity()
    val scope = rememberCoroutineScope()
    var number by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var answers by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var phase by remember { mutableStateOf<Phase>(Phase.Asking) }
    var lastReject by remember { mutableStateOf<TouchqueRejectReason?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val focus = remember { FocusRequester() }
    val phishing = live.mirror?.isPhishing == true
    val remaining = ((live.expiresAtMs - now + 999) / 1000).coerceAtLeast(0)

    fun show(outcome: TouchqueOutcome) {
        // The refusals the core keeps the request for: nothing was decided, the user tries again on
        // this screen. A line for people, never the server's developer text.
        if (outcome is TouchqueOutcome.Refused && outcome.isRetryable) {
            phase = Phase.Error(s.retryLine(outcome.code))
            return
        }
        phase = Phase.Done(outcome)
        scope.launch {
            delay(
                when (outcome) {
                    is TouchqueOutcome.Approved -> if (outcome.provisional) 3500 else 1200
                    is TouchqueOutcome.Rejected -> if (lastReject == null || lastReject == TouchqueRejectReason.DECLINE) 1000 else 3000
                    is TouchqueOutcome.Refused -> 3500
                },
            )
            onFinished(outcome)
        }
    }

    LaunchedEffect(live.id) {
        while (true) {
            now = System.currentTimeMillis()
            // Also after a retryable error: the host keeps this screen until it finishes.
            if ((phase == Phase.Asking || phase is Phase.Error) && live.expiresAtMs <= now) show(TouchqueOutcome.Refused("REQUEST_EXPIRED", s.expired))
            delay(500)
        }
    }

    Box(Modifier.fillMaxSize().background(theme.background)) {
        val done = phase as? Phase.Done
        if (done != null) {
            Result(done.outcome, theme, name, lastReject) { onFinished(done.outcome) }
            return@Box
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Logo(theme, name, accent)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.asking.fill(name), color = theme.secondaryText, fontSize = 14.sp)
                    Text(live.title, color = theme.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                }
                Countdown(live, now, remaining, accent, theme)
            }
            if (phishing) Banner(s.phishingTitle, s.phishingBody.fill(live.mirror?.host ?: "?"), theme.danger, theme)
            if (onCall && live.callAware) Banner(s.onCallTitle, s.onCallBody, theme.danger, theme)
            live.risk?.takeIf { it.isVisible && !phishing }?.let { risk ->
                Banner(s.riskTitle, risk.reasons.mapNotNull { s.riskReasons[it] }.joinToString("\n") { "• $it" }, if (risk.isHigh) theme.danger else theme.warning, theme)
            }
            Details(live, theme)
            live.questions.forEach { q ->
                // A Second Thought question: two equal answers, none chosen until the user taps one.
                Text(q.text, color = theme.text, fontWeight = FontWeight.Medium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf(true to s.yes, false to s.no).forEach { (value, label) ->
                        val chosen = answers[q.id] == value
                        Button(
                            onClick = { answers = answers + (q.id to value) },
                            shape = RoundedCornerShape(theme.cornerRadius),
                            colors = ButtonDefaults.buttonColors(containerColor = if (chosen) accent else theme.surface, contentColor = if (chosen) theme.onAccent else theme.text),
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("touchque-answer-${q.id}-${if (value) "yes" else "no"}"),
                        ) { Text(label, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
            if (live.asksNumber) {
                Text(s.typeNumber, color = theme.text, fontWeight = FontWeight.Medium)
                BasicTextField(
                    value = number,
                    onValueChange = { v -> number = v.filter { it.isDigit() }.take(live.numberDigits ?: 2) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.focusRequester(focus).testTag("touchque-number"),
                    decorationBox = {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            repeat(live.numberDigits ?: 2) { i ->
                                Box(
                                    Modifier.size(52.dp, 60.dp).clip(RoundedCornerShape(12.dp)).background(theme.surface)
                                        .border(2.dp, if (i == number.length) accent else Color.Transparent, RoundedCornerShape(12.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(number.getOrNull(i)?.toString() ?: "", fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = theme.text)
                                }
                            }
                        }
                    },
                )
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
            }
            live.codeReply?.let { reply ->
                Text(s.codeFrom[reply.channel] ?: s.typeCode, color = theme.text, fontWeight = FontWeight.Medium)
                reply.target?.let { Text(it, color = theme.secondaryText, fontSize = 12.sp) }
                BasicTextField(
                    value = code,
                    onValueChange = { code = it.take(reply.maxLength + 4) },
                    keyboardOptions = KeyboardOptions(keyboardType = if (reply.numeric) KeyboardType.NumberPassword else KeyboardType.Ascii),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 20.sp, fontFamily = FontFamily.Monospace, color = theme.text),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(theme.surface).padding(14.dp).testTag("touchque-code"),
                )
            }
            (phase as? Phase.Error)?.let { Text(it.message, color = theme.danger, fontSize = 13.sp, modifier = Modifier.testTag("touchque-error")) }
            val canApprove = !phishing && remaining > 0 && phase != Phase.Working &&
                (!live.asksNumber || number.length == live.numberDigits) &&
                (live.codeReply == null || code.count { it != ' ' && it != '-' } >= live.codeReply.minLength) &&
                live.questions.all { answers.containsKey(it.id) }
            // After an approval that did not go through, the same button tries again.
            val approvalFailed = phase is Phase.Error && lastReject == null
            Button(
                onClick = {
                    val host = activity ?: return@Button
                    lastReject = null
                    phase = Phase.Working
                    scope.launch {
                        try {
                            show(Touchque.approve(host, live, number, code, answers))
                        } catch (e: TouchqueException) {
                            phase = if (e.code == "authentication_cancelled") Phase.Asking else Phase.Error(e.message ?: e.code)
                        }
                    }
                },
                enabled = canApprove,
                shape = RoundedCornerShape(theme.cornerRadius),
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = theme.onAccent, disabledContainerColor = accent.copy(alpha = 0.35f), disabledContentColor = theme.onAccent),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("touchque-approve"),
            ) {
                if (phase == Phase.Working) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = theme.onAccent, strokeWidth = 2.dp)
                } else {
                    Text(if (approvalFailed) s.tryAgain else s.approve, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                }
            }
            fun reject(reason: TouchqueRejectReason) {
                lastReject = reason
                phase = Phase.Working
                scope.launch {
                    try {
                        show(Touchque.reject(live, reason))
                    } catch (e: TouchqueException) {
                        phase = Phase.Error(e.message ?: e.code)
                    }
                }
            }
            Button(
                onClick = { reject(TouchqueRejectReason.DECLINE) },
                enabled = phase != Phase.Working,
                shape = RoundedCornerShape(theme.cornerRadius),
                colors = ButtonDefaults.buttonColors(containerColor = theme.surface, contentColor = theme.text),
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag("touchque-deny"),
            ) { Text(s.deny, fontWeight = FontWeight.SemiBold, fontSize = 17.sp) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { reject(TouchqueRejectReason.NOT_ME) }) { Text(s.notMe, color = theme.danger, fontSize = 13.sp) }
                if (live.callAware) TextButton(onClick = { reject(TouchqueRejectReason.COACHED) }) { Text(s.coached, color = theme.danger, fontSize = 13.sp, textAlign = TextAlign.End) }
            }
            Attribution(theme)
        }
    }
}

/** "Secured by Touchque" under each screen, in the theme's colours. It is always there: the brand leads, Touchque is named once, small. */
@Composable
internal fun Attribution(theme: TouchqueTheme) {
    Text(
        theme.strings.attribution,
        color = theme.secondaryText,
        fontSize = 11.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("touchque-attribution"),
    )
}

@Composable
internal fun Logo(theme: TouchqueTheme, name: String, accent: Color, size: Int = 48) {
    val server = remember { Touchque.serverLogo() }
    val modifier = Modifier.size(size.dp).clip(RoundedCornerShape(12.dp))
    when {
        theme.logo != null -> Image(theme.logo, contentDescription = name, modifier = modifier)
        server != null -> Image(server.asImageBitmap(), contentDescription = name, modifier = modifier)
        else -> Box(modifier.background(accent), contentAlignment = Alignment.Center) {
            Text(name.take(1).uppercase(), color = theme.onAccent, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun Countdown(request: TouchqueRequest, now: Long, remaining: Long, accent: Color, theme: TouchqueTheme) {
    val fraction = ((request.expiresAtMs - now).toFloat() / request.lifetimeMs).coerceIn(0f, 1f)
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(40.dp)) {
            drawArc(theme.surface, 0f, 360f, false, topLeft = Offset(4f, 4f), size = Size(size.width - 8f, size.height - 8f), style = Stroke(8f))
            drawArc(if (remaining <= 10) theme.danger else accent, -90f, 360f * fraction, false, topLeft = Offset(4f, 4f), size = Size(size.width - 8f, size.height - 8f), style = Stroke(8f))
        }
        Text("$remaining", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = theme.text)
    }
}

@Composable
internal fun Banner(title: String, body: String, color: Color, theme: TouchqueTheme) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(theme.cornerRadius)).background(color.copy(alpha = 0.1f))
            .border(BorderStroke(1.dp, color.copy(alpha = 0.35f)), RoundedCornerShape(theme.cornerRadius)).padding(14.dp),
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color).align(Alignment.Top))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, color = theme.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            if (body.isNotEmpty()) Text(body, color = theme.secondaryText, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Details(request: TouchqueRequest, theme: TouchqueTheme) {
    val s = theme.strings
    val origin = listOfNotNull(request.origin.location, request.origin.summary).joinToString(" · ")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(theme.cornerRadius)).background(theme.surface)) {
        if (request.critical) Text(s.critical, color = theme.warning, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 14.dp, top = 12.dp))
        request.details.forEachIndexed { i, d ->
            Row_(d.label, d.value, theme)
            if (i < request.details.size - 1) HorizontalDivider(Modifier.padding(start = 14.dp))
        }
        if (origin.isNotEmpty()) {
            if (request.details.isNotEmpty()) HorizontalDivider(Modifier.padding(start = 14.dp))
            Row_(s.from, origin, theme)
        }
        if (request.details.isEmpty() && origin.isEmpty() && request.summary.isNotEmpty()) {
            Text(request.summary, color = theme.secondaryText, modifier = Modifier.padding(14.dp))
        }
    }
}

@Composable
private fun Row_(label: String, value: String, theme: TouchqueTheme) {
    Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
        Text(label, color = theme.secondaryText, fontSize = 12.sp)
        Text(value, color = theme.text, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun Result(outcome: TouchqueOutcome, theme: TouchqueTheme, name: String, lastReject: TouchqueRejectReason?, onClose: () -> Unit) {
    val s = theme.strings
    val (color, title, body) = when (outcome) {
        is TouchqueOutcome.Approved -> Triple(theme.success, s.approved, if (outcome.provisional) s.approvedProvisional else null)
        is TouchqueOutcome.Rejected -> Triple(theme.danger, s.denied, if (lastReject == TouchqueRejectReason.NOT_ME || lastReject == TouchqueRejectReason.COACHED) s.reported.fill(name) else null)
        is TouchqueOutcome.Refused -> Triple(theme.danger, s.denied, s.refused[outcome.code] ?: outcome.message)
    }
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
            Text(if (outcome is TouchqueOutcome.Approved) "✓" else "✕", color = Color.White, fontSize = 36.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))
        Text(title, color = theme.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("touchque-result"))
        body?.let { Text(it, color = theme.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp)) }
        TextButton(onClick = onClose, modifier = Modifier.padding(top = 8.dp)) { Text(s.close) }
        Attribution(theme)
    }
}
