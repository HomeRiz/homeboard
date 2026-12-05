package com.evofactory.homeboard

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.FilterChip
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

/**
 * Adds or edits one camera: its name, then its main stream and optional substream, each with two
 * RTSP addresses, through a relay (e.g. Frigate's restream) and direct to the camera, which one plays
 * ("Use relay", when it has both; the other is tried at once when it fails), whether to stretch it to
 * 16:9 and whether to use its audio track. The transport is in the Advanced tab. Test connects to the
 * streams as entered, without saving them.
 */
@OptIn(ExperimentalTvMaterial3Api::class) // FilterChip
@Composable
fun CameraDialog(
    camera: Camera,
    isNew: Boolean,
    onSave: (Camera) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(camera.name) }
    var relay by remember { mutableStateOf(camera.relayUrl) }
    var direct by remember { mutableStateOf(camera.directUrl) }
    var subRelay by remember { mutableStateOf(camera.subRelayUrl) }
    var subDirect by remember { mutableStateOf(camera.subDirectUrl) }
    var useRelay by remember { mutableStateOf(camera.playsRelay) }
    var subUseRelay by remember { mutableStateOf(camera.subPlaysRelay) }
    var useTcp by remember { mutableStateOf(camera.useTcp) }
    var useAudio by remember { mutableStateOf(camera.useAudio) }
    var useSubstreamAudio by remember { mutableStateOf(camera.useSubstreamAudio) }
    var stretch by remember { mutableStateOf(camera.stretch) }
    var stretchSubstream by remember { mutableStateOf(camera.stretchSubstream) }
    var advanced by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val nameField = remember { FocusRequester() }
    val saveButton = remember { FocusRequester() }
    val fields = remember { ListFocus() }

    // As saved: the addresses trimmed, and the choices that play
    val edited = camera.copy(
        name = name.trim(),
        relayUrl = relay.trim(),
        directUrl = direct.trim(),
        subRelayUrl = subRelay.trim(),
        subDirectUrl = subDirect.trim(),
        // The default stays null, so it follows the addresses given later
        useRelay = if (useRelay) null else false,
        subUseRelay = if (subUseRelay) true else null,
        useTcp = useTcp,
        useAudio = useAudio,
        useSubstreamAudio = useSubstreamAudio,
        stretch = stretch,
        stretchSubstream = stretchSubstream,
    )
    val addresses = listOf(edited.relayUrl, edited.directUrl, edited.subRelayUrl, edited.subDirectUrl)
    val canTest = edited.url.isNotEmpty() && addresses.all { it.isEmpty() || isValidRtspUrl(it) }
    val canSave = name.isNotBlank() && canTest
    val title = if (isNew) "Add camera" else "Edit camera"
    val invalid = listOf("main stream's relay", "main stream's direct", "substream's relay", "substream's direct")
        .zip(addresses).firstOrNull { (_, address) -> address.isNotEmpty() && !isValidRtspUrl(address) }?.first

    fun save() {
        if (!canSave) return
        keyboard?.hide()
        onSave(edited)
        onDismiss()
    }

    TopDialog(
        title = title,
        onDismiss = onDismiss,
        fullWidth = true,
        tabs = listOf(
            DialogTab(title, selected = !advanced) { advanced = false },
            DialogTab("Advanced", selected = advanced) { advanced = true },
        ),
        // Greyed out until there's a name and a valid rtsp:// address
        buttons = listOf(
            DialogButton("Test", enabled = canTest) { testing = true },
            DialogButton("Save", enabled = canSave, primary = true, focus = saveButton, onClick = ::save),
        ),
        contentFocus = {
            if (advanced) {
                fields.current(listOf("tcp", "udp"))
            } else {
                fields.current(listOf("name") + STREAM_KEYS.flatMap { prefix -> STREAM_ROWS.map { prefix + it } })
            }
        },
        hint = invalid?.let { "The $it address must start with rtsp:// and have the camera's or relay's address" },
    ) {
        if (advanced) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Transport", style = MaterialTheme.typography.titleSmall)
                FilterChip(selected = useTcp, onClick = { useTcp = true }, modifier = fields.row("tcp").ringToTop(right = false)) { Text("TCP") }
                FilterChip(selected = !useTcp, onClick = { useTcp = false }, modifier = fields.row("udp").ringToTop(left = false)) { Text("UDP") }
            }
            Text(
                if (useTcp) {
                    "TCP: works through firewalls and VLANs. Lost packets are resent, which can add delay."
                } else {
                    "UDP: lowest delay; lost packets show as glitches. The camera must be able to send UDP " +
                        "to the TV. If no video arrives within 8 s, the player switches to TCP."
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(12.dp),
            )
            return@TopDialog
        }
        TvTextField(
            value = name,
            onValueChange = { name = it },
            placeholder = "Name, e.g. Front door",
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Next,
            onImeAction = {
                keyboard?.hide()
                fields.requester("main:relay").requestFocus()
            },
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 12.dp, end = 12.dp).focusRequester(nameField).then(fields.row("name")).ringToTop()
                // The switches are at the end of the line in between: the remote would go past them
                .focusProperties { down = fields.requester("main:useRelay") },
        )
        StreamFields(
            "Main Stream", "main:", fields, up = nameField, down = fields.requester("sub:useRelay"),
            relay = relay, onRelay = { relay = it }, relayPlaceholder = "rtsp://user:password@frigate:8554/front_door",
            direct = direct, onDirect = { direct = it }, directPlaceholder = "rtsp://user:password@192.168.1.10:554/stream1",
            useRelay = useRelay, onUseRelay = { useRelay = it },
            stretch = stretch, onStretch = { stretch = it }, audio = useAudio, onAudio = { useAudio = it },
            onDone = { fields.requester("sub:relay").requestFocus() },
            scope = this,
        )
        StreamFields(
            "Sub Stream (for small previews)", "sub:", fields, up = fields.requester("main:direct"), down = null,
            relay = subRelay, onRelay = { subRelay = it }, relayPlaceholder = "Optional",
            direct = subDirect, onDirect = { subDirect = it }, directPlaceholder = "Optional",
            useRelay = subUseRelay, onUseRelay = { subUseRelay = it },
            stretch = stretchSubstream, onStretch = { stretchSubstream = it }, audio = useSubstreamAudio, onAudio = { useSubstreamAudio = it },
            onDone = { if (canSave) saveButton.requestFocus() },
            scope = this,
        )
        LaunchedEffect(Unit) { nameField.requestFocus() }
    }
    if (testing) {
        CameraTestDialog(edited.name, edited.url, edited.substreamUrl, useAudio, useSubstreamAudio, onDismiss = { testing = false })
    }
}

// Each stream's rows, after its prefix ("main:", "sub:"), in the remote's order
private val STREAM_KEYS = listOf("main:", "sub:")
private val STREAM_ROWS = listOf("useRelay", "stretch", "audio", "relay", "direct")

/**
 * One stream: its title with its switches at the end of the line, then its relay's address and the
 * camera's own, each under its label. "Use relay" is greyed out unless it has both: with one, it
 * shows whether that one is the relay's. Down from the switches goes to the relay's address, and Up
 * from it back to them; [up] is above the switches, [down] below the camera's address.
 */
@Composable
private fun StreamFields(
    title: String,
    key: String,
    fields: ListFocus,
    up: FocusRequester,
    down: FocusRequester?,
    relay: String,
    onRelay: (String) -> Unit,
    relayPlaceholder: String,
    direct: String,
    onDirect: (String) -> Unit,
    directPlaceholder: String,
    useRelay: Boolean,
    onUseRelay: (Boolean) -> Unit,
    stretch: Boolean,
    onStretch: (Boolean) -> Unit,
    audio: Boolean,
    onAudio: (Boolean) -> Unit,
    onDone: () -> Unit,
    scope: TopDialogScope,
) = with(scope) {
    val keyboard = LocalSoftwareKeyboardController.current
    val both = relay.isNotBlank() && direct.isNotBlank()
    val relayField = fields.requester("${key}relay")
    val directField = fields.requester("${key}direct")
    val switchFocus = Modifier.focusProperties {
        this.up = up
        this.down = relayField
    }
    StreamTitle(title) {
        SwitchToggle(
            "Use relay",
            if (both) useRelay else relay.isNotBlank(),
            { if (both) onUseRelay(!useRelay) },
            fields.row("${key}useRelay").ringToTop(right = false).then(switchFocus),
            enabled = both,
        )
        SwitchToggle("Stretch to 16:9", stretch, { onStretch(!stretch) }, fields.row("${key}stretch").then(switchFocus))
        SwitchToggle("Use audio track", audio, { onAudio(!audio) }, fields.row("${key}audio").ringToTop(left = false).then(switchFocus))
    }
    FieldLabel("Relay")
    TvTextField(
        value = relay,
        onValueChange = onRelay,
        placeholder = relayPlaceholder,
        keyboardType = KeyboardType.Uri,
        imeAction = ImeAction.Next,
        onImeAction = {
            keyboard?.hide()
            directField.requestFocus()
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).then(fields.row("${key}relay")).ringToTop()
            .focusProperties { this.up = fields.requester("${key}useRelay") },
    )
    FieldLabel("Direct to camera")
    TvTextField(
        value = direct,
        onValueChange = onDirect,
        placeholder = directPlaceholder,
        keyboardType = KeyboardType.Uri,
        imeAction = if (down == null) ImeAction.Done else ImeAction.Next,
        onImeAction = {
            keyboard?.hide()
            onDone()
        },
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = if (down == null) 12.dp else 0.dp)
            .then(fields.row("${key}direct")).ringToTop()
            .focusProperties { if (down != null) this.down = down },
    )
}

/** A field's name over it */
@Composable
private fun FieldLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 2.dp),
    )
}

/** A stream's title over its address, with its [switches] at the end of the line */
@Composable
private fun StreamTitle(title: String, switches: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 16.dp, end = 12.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        switches()
    }
}

/** A [label] and a small switch, which OK turns on or off */
@Composable
private fun SwitchToggle(label: String, on: Boolean, onToggle: () -> Unit, modifier: Modifier, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onToggle,
        // Greyed out, still selectable, so the remote's way through the row doesn't change
        modifier = modifier.graphicsLayer { alpha = if (enabled) 1f else 0.4f },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = colors.onSurfaceVariant,
            focusedContainerColor = colors.onSurface,
            focusedContentColor = colors.inverseOnSurface,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            SwitchMark(on, LocalContentColor.current)
        }
    }
}

/** rtsp:// or rtsps:// with a host, e.g. rtsp://user:pass@192.168.1.10:554/stream1 */
private fun isValidRtspUrl(url: String): Boolean {
    val uri = Uri.parse(url)
    return uri.scheme?.lowercase() in setOf("rtsp", "rtsps") && !uri.host.isNullOrEmpty()
}
