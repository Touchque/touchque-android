package com.example.demoshop

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import com.touchque.sdk.Touchque
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.TouchqueFeatureRefusal
import com.touchque.sdk.ui.TouchqueApprovalHost
import com.touchque.sdk.ui.TouchqueOfflineCodeScreen
import com.touchque.sdk.ui.TouchqueTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/*
 * Demo Shop for Android: the shop's own app approves the customer's sensitive actions with the
 * Touchque Mobile SDK, in the shop's brand. The shop's backend (backend/server.mjs) holds the
 * Touchque API key; this app talks only to that backend's four routes (POST /demo/session,
 * POST /demo/mobile/enroll, POST /demo/address, GET /demo/requests/{id}) and, through the SDK, to
 * Touchque (README.md next to this module).
 * Push: a real shop wires FCM (Touchque.setPushToken in FirebaseMessagingService.onNewToken,
 * Touchque.handlePush(message.data) in onMessageReceived). This sample has no Firebase project, so
 * requests arrive while the app is open.
 */

/** Where the sample connects: the build's values (example/build.gradle.kts), or a debug build's launch extras. */
internal object DemoSettings {
    fun prefs(context: Context) = context.getSharedPreferences("demo", Context.MODE_PRIVATE)

    fun touchqueUrl(context: Context): String = debugOverride(context, "touchqueURL") ?: BuildConfig.TOUCHQUE_URL
    fun backendUrl(context: Context): String = debugOverride(context, "demoBackend") ?: BuildConfig.DEMO_BACKEND

    fun touchqueConfig(url: String) = Touchque.Config(baseUrl = url, promptTitle = { "Approve in Demo Shop: ${it.title}" })

    private fun debugOverride(context: Context, key: String): String? =
        if (BuildConfig.DEBUG) prefs(context).getString(key, null) else null
}

class DemoShopApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Once, when the app starts: from then on the SDK connects in the foreground and keeps the enrollment fresh.
        try {
            Touchque.configure(this, DemoSettings.touchqueConfig(DemoSettings.touchqueUrl(this)))
        } catch (e: TouchqueException) {
            // insecure_base_url: -PtouchqueApiUrl must be https:// (plain http only to this computer in a debug build).
            Log.e("DemoShop", "Touchque is not configured: ${e.message}")
        }
    }
}

private val Brand = Color(0xFF0D7D66)
private val Theme = TouchqueTheme(accent = Brand, displayName = "Demo Shop")

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) applyDebugExtras()
        val shop = Shop(this, DemoSettings.backendUrl(this))
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Brand)) {
                Box(Modifier.fillMaxSize().background(Color.White).safeDrawingPadding()) {
                    // Every Touchque request and "Was this you?" shows over the app, in the shop's brand.
                    TouchqueApprovalHost(Theme) { ShopScreens(shop) }
                }
            }
        }
    }

    /**
     * Debug builds only, for end-to-end tests on an emulator:
     *   adb shell am start -n com.example.demoshop/.MainActivity -e demoBackend <url> -e touchqueURL <url> -e simulateCall active
     * A release build ignores them: this is the exported launcher activity, so any app could send them.
     */
    private fun applyDebugExtras() {
        val prefs = DemoSettings.prefs(this)
        intent.getStringExtra("demoBackend")?.let { prefs.edit().putString("demoBackend", it).apply() }
        intent.getStringExtra("touchqueURL")?.let { url ->
            try {
                Touchque.configure(applicationContext, DemoSettings.touchqueConfig(url)) // a second call replaces the settings
                prefs.edit().putString("touchqueURL", url).apply()
            } catch (e: TouchqueException) {
                Log.w("DemoShop", "touchqueURL not used: ${e.message}")
            }
        }
        intent.getStringExtra("simulateCall")?.let { Touchque.debugSimulateCall(it.ifEmpty { null }) }
    }
}

/** The shop's own session and backend calls. The app never holds a Touchque API key. */
class Shop(private val context: Context, private val backend: String) {
    private val http = OkHttpClient()
    private val prefs = context.getSharedPreferences("demo", Context.MODE_PRIVATE)
    var session by mutableStateOf(prefs.getString("session", null))
    var email by mutableStateOf(prefs.getString("email", "") ?: "")
    var address by mutableStateOf(prefs.getString("address", "1 Market Street, Springfield") ?: "")
    var status by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var askReplace by mutableStateOf(false)

    suspend fun call(method: String, path: String, body: JSONObject?): Pair<Int, JSONObject> = withContext(Dispatchers.IO) {
        check(backend.isNotEmpty()) {
            "Set the shop backend's address: build with -PdemoShopBackendUrl=http://10.0.2.2:4600 for the emulator, or an https:// address (see README.md)."
        }
        val builder = Request.Builder().url(backend.trimEnd('/') + path)
        session?.let { builder.header("Authorization", "Bearer $it") }
        builder.method(method, body?.toString()?.toRequestBody("application/json".toMediaType()))
        http.newCall(builder.build()).execute().use { r -> r.code to runCatching { JSONObject(r.body?.string().orEmpty()) }.getOrDefault(JSONObject()) }
    }

    suspend fun run(block: suspend () -> Unit) {
        busy = true
        try { block() } catch (e: Exception) { status = e.message } finally { busy = false }
    }

    suspend fun signIn(value: String) = run {
        val (code, r) = call("POST", "/demo/session", JSONObject().put("email", value))
        if (code != 200) error(r.optString("error"))
        session = r.getString("session")
        email = r.getString("email")
        prefs.edit().putString("session", session).putString("email", email).apply()
    }

    suspend fun signOut() {
        Touchque.unenroll()
        session = null
        status = null
        prefs.edit().remove("session").apply()
    }

    /**
     * The shop's backend asks Touchque for a one-time token for this customer; the SDK spends it.
     * replace: true moves the approver role from the customer's other phone to this one, so it is
     * sent only after the customer said yes (askReplace). A production app also checks the
     * customer again first (a fresh sign-in or a step-up); the demo backend takes it only within
     * 5 minutes of the sign-in (403 sign_in_again otherwise).
     */
    suspend fun enableApprovals(replace: Boolean = false) = run {
        val (code, r) = call("POST", "/demo/mobile/enroll", JSONObject().apply { if (replace) put("replace", true) })
        if (code == 409 && r.optString("code") == "already_enrolled") { askReplace = true; return@run }
        // 403 feature_off / feature_not_in_plan / feature_read_only: the workspace can't use the Mobile SDK (yet).
        if (TouchqueFeatureRefusal.of(r.optString("code").ifEmpty { r.optString("error") }) != null) { status = NOT_ENABLED; return@run }
        if (code != 201) error(r.optString("error", "The shop answered $code"))
        try {
            Touchque.enroll(r.getString("enrollmentToken"))
            status = "Approvals are on for this phone."
        } catch (e: TouchqueException) {
            status = if (e.featureRefusal != null) NOT_ENABLED else e.message
        }
    }

    /** A sensitive change: the shop's backend asks Touchque, the approval pops up here. */
    suspend fun changeAddress(newAddress: String) = run {
        val (code, r) = call("POST", "/demo/address", JSONObject().put("address", newAddress))
        if (code != 200) error(r.optString("error", "The shop answered $code"))
        val id = r.getString("requestId")
        // Number matching: the screen that asked shows the number (here, the shop), the approval asks for it.
        val number = if (r.isNull("number")) null else r.optString("number").takeIf { it.isNotEmpty() }
        status = if (number == null) "Waiting for your approval…" else "Waiting for your approval… Number: $number"
        // The approval opens over the shop at once: a toast stays readable above it.
        number?.let { Toast.makeText(context, "Number to type in the approval: $it", Toast.LENGTH_LONG).show() }
        var final = "EXPIRED"
        for (i in 0 until 90) {
            val s = call("GET", "/demo/requests/$id", null).second.optString("status")
            if (s.isNotEmpty() && s != "PENDING") { final = s; break }
            delay(1000)
        }
        if (final == "CONFIRMED") {
            address = newAddress
            prefs.edit().putString("address", newAddress).apply()
            status = "Delivery address updated."
        } else {
            status = "Address not changed (${final.lowercase()})."
        }
    }

    private companion object {
        const val NOT_ENABLED = "Approvals in this app aren't available yet: the Mobile SDK is not enabled for the shop's Touchque workspace."
    }
}

@Composable
private fun ShopScreens(shop: Shop) {
    var offline by remember { mutableStateOf(false) }
    when {
        shop.session == null -> SignIn(shop)
        offline -> Column {
            TextButton(onClick = { offline = false }) { Text("‹ Account") }
            TouchqueOfflineCodeScreen(Theme)
        }
        else -> Account(shop) { offline = true }
    }
}

@Composable
private fun SignIn(shop: Shop) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("ada@demo-shop.example") }
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(16.dp)).background(Brand))
        Text("Demo Shop", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        OutlinedTextField(email, { email = it }, label = { Text("E-mail") }, modifier = Modifier.fillMaxWidth().testTag("email"))
        Button(onClick = { scope.launch { shop.signIn(email) } }, enabled = !shop.busy, modifier = Modifier.fillMaxWidth().height(50.dp).testTag("signIn")) { Text("Sign in") }
        shop.status?.let { Text(it, color = Color.Gray) }
    }
}

@Composable
private fun Account(shop: Shop, openOffline: () -> Unit) {
    val scope = rememberCoroutineScope()
    val enrollment by Touchque.enrollment.collectAsState()
    val connection by Touchque.connectionState.collectAsState()
    var newAddress by remember { mutableStateOf("12 Harbour Road, Springfield") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Account", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Card { Row { Text("Signed in as", Modifier.weight(1f)); Text(shop.email, color = Color.Gray) } }
        Text("Approvals", color = Color.Gray, fontWeight = FontWeight.SemiBold)
        Card {
            val e = enrollment
            if (e != null) {
                Text("✓ On for this phone", color = Brand, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("enrolled"))
                Row { Text("Signed by", Modifier.weight(1f)); Text(if (e.hardwareKey) "Android Keystore" else "Device secret", color = Color.Gray) }
                Row { Text("Connection", Modifier.weight(1f)); Text(connection.name.lowercase().replaceFirstChar { it.uppercase() }, color = Color.Gray) }
                TextButton(onClick = openOffline) { Text("Offline code ›") }
            } else {
                TextButton(onClick = { scope.launch { shop.enableApprovals() } }, enabled = !shop.busy, modifier = Modifier.testTag("enable")) {
                    Text("Approve sensitive changes in this app")
                }
            }
        }
        Text("Changes to your account and payments you start on the website are confirmed here.", color = Color.Gray, fontSize = 13.sp)
        Text("Delivery address", color = Color.Gray, fontWeight = FontWeight.SemiBold)
        Card {
            Text(shop.address, modifier = Modifier.testTag("address"))
            OutlinedTextField(newAddress, { newAddress = it }, label = { Text("New address") }, modifier = Modifier.fillMaxWidth())
            Button(
                onClick = { scope.launch { shop.changeAddress(newAddress) } },
                enabled = enrollment != null && !shop.busy && newAddress.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = Brand),
                modifier = Modifier.fillMaxWidth().testTag("saveAddress"),
            ) { Text("Save new address") }
        }
        shop.status?.let { Card { Text(it, modifier = Modifier.testTag("status")) } }
        TextButton(onClick = { scope.launch { shop.signOut() } }) { Text("Sign out", color = Color(0xFFD62828)) }
        Spacer(Modifier.height(24.dp))
    }
    if (shop.askReplace) {
        // 409 already_enrolled: replace: true only after the customer says yes.
        AlertDialog(
            onDismissRequest = { shop.askReplace = false },
            title = { Text("Move approvals") },
            text = { Text("Another phone approves for you. Move approvals to this phone?") },
            confirmButton = { TextButton(onClick = { shop.askReplace = false; scope.launch { shop.enableApprovals(replace = true) } }) { Text("Move here") } },
            dismissButton = { TextButton(onClick = { shop.askReplace = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFF2F3F5)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
    }
}
