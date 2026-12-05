package com.evofactory.homeboard

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text

/**
 * "Import from Frigate": reads Frigate's cameras and go2rtc streams, and adds them to the TV's
 * cameras with both addresses of each stream, the relay and the camera's own. Cameras already here
 * (sharing an address) are brought up to date instead. Frigate masks the cameras' own logins: those
 * come from the cameras already here, else from the camera login typed here, else the stream keeps
 * its relay only. Before Frigate is set up, it says so and offers to set it up. As the iPad's
 * `FrigateCameraImportDialog`.
 */
@Composable
fun FrigateCameraImportDialog(
    frigate: FrigateServer,
    cameras: List<Camera>,
    onImport: (List<Camera>) -> Unit,
    onSetUpFrigate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val frigateSetUp = frigate.isSet || frigate.trustsFirstCertificate
    var found by remember { mutableStateOf<FrigateCameraImport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var unchecked by remember { mutableStateOf(emptySet<String>()) }
    var relayUser by remember { mutableStateOf("") }
    var relayPassword by remember { mutableStateOf("") }
    var cameraUser by remember { mutableStateOf("") }
    var cameraPassword by remember { mutableStateOf("") }
    val rows = remember { ListFocus() }
    val actionButton = remember { FocusRequester() }

    LaunchedEffect(frigateSetUp) {
        if (!frigateSetUp || found != null) return@LaunchedEffect
        val host = Uri.parse(frigate.url).host
        if (host.isNullOrEmpty()) {
            error = "Frigate's address isn't set. Set it in the Frigate settings, then import again."
            return@LaunchedEffect
        }
        try {
            found = FrigateCameraImport(FrigateClient(frigate).configuration(), host)
        } catch (e: FrigateException) {
            error = "Couldn't read Frigate's cameras from ${frigate.url}/api/config: ${e.message}"
        }
    }

    val relayLogin = RtspLogin(relayUser, relayPassword).takeIf { !it.isEmpty }
    val cameraLogin = RtspLogin(cameraUser, cameraPassword).takeIf { !it.isEmpty }
    val plans = found?.let { f -> f.offers.map { it to f.plan(it, cameras, relayLogin, cameraLogin) } }.orEmpty()
    val chosen = plans.filter { (offer, plan) -> plan.changes && offer.id !in unchecked }

    fun importChosen() {
        val f = found ?: return
        if (chosen.isEmpty()) return
        keyboard?.hide()
        val (list, added, updated) = f.apply(chosen.map { it.first }, cameras, relayLogin, cameraLogin)
        AppLog.i("Frigate", "Imported cameras from Frigate: $added added, $updated updated")
        onImport(list)
        val parts = listOfNotNull(
            when (added) { 0 -> null; 1 -> "1 camera added"; else -> "$added cameras added" },
            when (updated) { 0 -> null; 1 -> "1 updated"; else -> "$updated updated" },
        )
        Toast.makeText(context, parts.joinToString(", ").ifEmpty { "No camera changed" }, Toast.LENGTH_SHORT).show()
        onDismiss()
    }

    val needLogin = found?.let { f ->
        f.offers.filter { it.id !in unchecked && f.plan(it, cameras, relayLogin, null).leftOut > 0 }
    }.orEmpty()
    val showRelayLogin = found?.relayLoginMasked == true
    val showCameraLogin = needLogin.isNotEmpty() || cameraLogin != null
    val keys = plans.map { it.first.id } +
        (if (showRelayLogin) listOf("relayUser", "relayPassword") else emptyList()) +
        (if (showCameraLogin) listOf("cameraUser", "cameraPassword") else emptyList())

    TopDialog(
        title = "Import from Frigate",
        onDismiss = onDismiss,
        buttons = listOfNotNull(
            DialogButton("Set up Frigate", primary = true, focus = actionButton, onClick = onSetUpFrigate).takeIf { !frigateSetUp },
            DialogButton(if (chosen.isEmpty()) "Import" else "Import ${chosen.size}", enabled = chosen.isNotEmpty(), primary = true, focus = actionButton, onClick = ::importChosen)
                .takeIf { frigateSetUp && found != null },
        ),
        contentFocus = { rows.currentOrNull(keys) },
    ) {
        val dialog = this
        Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val f = found
            when {
                !frigateSetUp -> Explanation("Set up Frigate first to import your cameras from it.")
                error != null -> Explanation(error!!)
                f == null -> Explanation("Reading Frigate's configuration…")
                else -> {
                    if (f.offers.isEmpty()) Explanation("Frigate's configuration has no cameras and no go2rtc streams.")
                    plans.forEach { (offer, plan) ->
                        ChoiceRow(
                            offer.name,
                            importDetail(plan),
                            checked = plan.changes && offer.id !in unchecked,
                            modifier = rows.row(offer.id).ringToTop(),
                        ) {
                            if (plan.changes) unchecked = if (offer.id in unchecked) unchecked - offer.id else unchecked + offer.id
                        }
                    }
                    if (showRelayLogin) {
                        Explanation("Frigate doesn't give go2rtc's RTSP password: without it, only relays a camera here already has are imported.")
                        LoginFields("Relay username", relayUser, { relayUser = it }, "Relay password", relayPassword, { relayPassword = it }, "relay", rows, dialog)
                    }
                    if (showCameraLogin) {
                        Explanation(
                            if (needLogin.isEmpty()) "Every direct address has its login."
                            else "Frigate hides the cameras' own logins, and no camera here has the one for ${needLogin.joinToString { it.name }}. " +
                                "This login goes into all of them; left empty, those streams play through their relay only.",
                        )
                        LoginFields("Camera username", cameraUser, { cameraUser = it }, "Camera password", cameraPassword, { cameraPassword = it }, "camera", rows, dialog)
                    }
                }
            }
        }
        LaunchedEffect(found == null) { if (found != null && plans.isEmpty()) runCatching { actionButton.requestFocus() } }
    }
}

@Composable
private fun Explanation(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

/** A username and a password side by side, with [key] for the remote's place */
@Composable
private fun LoginFields(
    userLabel: String,
    user: String,
    onUser: (String) -> Unit,
    passwordLabel: String,
    password: String,
    onPassword: (String) -> Unit,
    key: String,
    rows: ListFocus,
    scope: TopDialogScope,
) = with(scope) {
    val keyboard = LocalSoftwareKeyboardController.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvTextField(
            value = user,
            onValueChange = onUser,
            placeholder = userLabel,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Next,
            onImeAction = { rows.requester("${key}Password").requestFocus() },
            modifier = Modifier.weight(1f).then(rows.row("${key}User")).ringToTop(right = false),
        )
        TvTextField(
            value = password,
            onValueChange = onPassword,
            placeholder = passwordLabel,
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
            onImeAction = { keyboard?.hide() },
            modifier = Modifier.weight(1f).then(rows.row("${key}Password")).ringToTop(left = false),
            visualTransformation = PasswordVisualTransformation(),
        )
    }
}

/** e.g. "New · main: relay + direct · sub: direct" */
private fun importDetail(plan: FrigateCameraPlan): String {
    val result = plan.result
        ?: return if (plan.leftOut > 0) "Its only addresses are its own, which need the camera login" else "Frigate gives no RTSP address for it"
    val status = plan.existing?.let { if (plan.changes) "Updates ${it.name}" else "Already here as ${it.name}" } ?: "New"
    fun kinds(relay: String, direct: String) =
        listOfNotNull("relay".takeIf { relay.isNotEmpty() }, "direct".takeIf { direct.isNotEmpty() }).takeIf { it.isNotEmpty() }?.joinToString(" + ")
    return listOfNotNull(
        status,
        kinds(result.relayUrl, result.directUrl)?.let { "main: $it" },
        kinds(result.subRelayUrl, result.subDirectUrl)?.let { "sub: $it" },
        when (plan.leftOut) {
            0 -> null
            1 -> "1 direct address without its login"
            else -> "${plan.leftOut} direct addresses without their login"
        },
    ).joinToString(" · ")
}
