package com.evofactory.homeboard

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * "Save clip": saves an alert's or detection's clip at Frigate, as its Export dialog does, with a name
 * and a case: none, one of Frigate's, or a new one. It saves what the clip covers as it plays, from
 * [start] to [end] in seconds since 1970, the padding and any widening included. Only admins may file
 * a clip in a case, so a viewer login gets no case choice. Saved clips show in the Clips tab's Saved
 * list once Frigate has made them. Save is selected when it opens: the name is filled in already, the
 * camera's name and when the alert started, and the case is none until chosen in its menu.
 */
@Composable
fun FrigateSaveClipDialog(feed: FrigateFeed, alert: FrigateAlert, start: Long, end: Long, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var name by remember {
        mutableStateOf("${alert.cameraName} · " + DateUtils.formatDateTime(context, (alert.startTime * 1000).toLong(),
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME))
    }
    // null for none, NEW_CASE for a new one, else a case's id
    var choice by remember { mutableStateOf<String?>(null) }
    var newCase by remember { mutableStateOf("") }
    var cases by remember { mutableStateOf<List<FrigateCase>?>(null) }
    // Whether this login may file clips in a case; null until Frigate has said
    var mayFile by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val saveButton = remember { FocusRequester() }
    val newCaseField = remember { FocusRequester() }
    val rows = remember { ListFocus() }

    LaunchedEffect(Unit) {
        runCatching { saveButton.requestFocus() }
        feed.client.role()?.let { role ->
            mayFile = role == "admin"
            AppLog.i("Frigate", "Save clip: Frigate's login is $role")
        }
        if (mayFile == false) return@LaunchedEffect
        cases = try {
            feed.client.cases()
        } catch (e: FrigateException) {
            // Frigate before 0.18 has no cases: the clip is saved in none
            AppLog.i("Frigate", "Save clip: no export cases from Frigate (${e.message})")
            null
        }
    }

    LaunchedEffect(choice) { if (choice == NEW_CASE) runCatching { newCaseField.requestFocus() } }

    val ready = !sending && (choice != NEW_CASE || newCase.isNotBlank())
    fun save() {
        if (!ready) return
        sending = true
        error = null
        scope.launch {
            try {
                feed.save(
                    context, alert, start, end, name.trim(),
                    caseId = choice?.takeIf { it != NEW_CASE },
                    newCase = newCase.trim().takeIf { choice == NEW_CASE },
                )
                onDismiss()
            } catch (e: FrigateException) {
                error = e.message
            } finally {
                sending = false
            }
        }
    }

    var caseMenu by remember { mutableStateOf(false) }
    val keys = listOf("name") + if (cases != null && mayFile != false) {
        listOf("case") + if (choice == NEW_CASE) listOf("newCase") else emptyList()
    } else emptyList()
    TopDialog(
        title = "Save clip",
        onDismiss = onDismiss,
        buttons = listOf(
            // Stays enabled while sending (presses are ignored), so the remote keeps its place on it
            DialogButton(if (sending) "Saving…" else "Save", enabled = choice != NEW_CASE || newCase.isNotBlank(), primary = true, focus = saveButton, onClick = ::save),
        ),
        contentFocus = { rows.current(keys) },
        hint = saveHint(start, end),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val fieldModifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            TvTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = "Name; empty, Frigate names it by camera and times",
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Done,
                onImeAction = {
                    keyboard?.hide()
                    saveButton.requestFocus()
                },
                modifier = fieldModifier.then(rows.row("name")).ringToTop(),
            )
            when {
                mayFile == false -> Text(
                    "Frigate lets only admins file saved clips in a case, and this login is a viewer.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                cases != null -> {
                    val chosen = cases.orEmpty().firstOrNull { it.id == choice }
                    Box {
                        CaseSelect(
                            when {
                                choice == NEW_CASE -> "New case"
                                chosen != null -> chosen.name
                                else -> "None"
                            },
                            fieldModifier.then(rows.row("case")).ringToTop(),
                        ) { caseMenu = true }
                        if (caseMenu) {
                            val options = listOf<FrigateCase?>(null) + cases.orEmpty()
                            ContextMenu(
                                title = "Case",
                                actions = options.map { case ->
                                    val label = case?.let {
                                        if (it.name.lowercase().startsWith(PRIVATE_CASE_PREFIX)) "${it.name} · not shown in Saved here" else it.name
                                    } ?: "None"
                                    MenuAction(if (case?.id == choice && choice != NEW_CASE) "✓  $label" else label) { choice = case?.id }
                                } + MenuAction(if (choice == NEW_CASE) "✓  New case…" else "New case…") {
                                    choice = NEW_CASE
                                },
                                onDismiss = { caseMenu = false },
                                placement = MenuPlacement.Below,
                                initialIndex = if (choice == NEW_CASE) options.size else options.indexOfFirst { it?.id == choice }.coerceAtLeast(0),
                            )
                        }
                    }
                    if (choice == NEW_CASE) {
                        TvTextField(
                            value = newCase,
                            onValueChange = { newCase = it },
                            placeholder = "New case's name",
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Done,
                            onImeAction = {
                                keyboard?.hide()
                                saveButton.requestFocus()
                            },
                            modifier = fieldModifier.focusRequester(newCaseField).then(rows.row("newCase")).ringToTop(),
                        )
                    }
                }
            }
            error?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = ErrorColor, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
    }
}

private const val NEW_CASE = "\u0000new"

/** The case, as a field like the name's: "Case: None ▾", OK opens the menu of cases */
@Composable
private fun CaseSelect(shown: String, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .onFocusChanged { focused = it.hasFocus }
            .clickable(onClick = onClick)
            .border(BorderStroke(if (focused) 3.dp else 1.dp, colors.border), RoundedCornerShape(8.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Case: ", style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
            Text(shown, style = MaterialTheme.typography.titleMedium, color = colors.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text("▾", style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
        }
    }
}

/** e.g. "Saves 14:31:56 to 14:32:41, 45 s: the clip as it plays now" */
private fun saveHint(start: Long, end: Long): String {
    val time = DateFormat.getTimeInstance(DateFormat.MEDIUM)
    val length = end - start
    val span = if (length >= 60) "${length / 60} min ${length % 60} s" else "$length s"
    return "Saves ${time.format(Date(start * 1000))} to ${time.format(Date(end * 1000))}, $span: the clip as it plays now"
}
