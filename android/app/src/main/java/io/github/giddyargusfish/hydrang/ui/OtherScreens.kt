package io.github.giddyargusfish.hydrang.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.giddyargusfish.hydrang.AppLog
import io.github.giddyargusfish.hydrang.BuildConfig
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.QueueDef
import io.github.giddyargusfish.hydrang.R
import io.github.giddyargusfish.hydrang.Schedule
import io.github.giddyargusfish.hydrang.Scheduler
import io.github.giddyargusfish.hydrang.Updates
import io.github.giddyargusfish.hydrang.WhenDone
import io.github.giddyargusfish.hydrang.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/** Desktop Scheduler window: queues on top, the chosen queue's schedule and files below. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SchedulerScreen(manager: DownloadManager, onBack: () -> Unit) {
    val context = LocalContext.current
    val queues by manager.queues.collectAsState()
    val items by manager.items.collectAsState()
    var current by remember { mutableStateOf(queues.firstOrNull()?.name ?: QueueDef.MAIN) }
    var naming by remember { mutableStateOf<String?>(null) }
    val q = queues.firstOrNull { it.name == current } ?: queues.first()
    var draft by remember(q.name) { mutableStateOf(q.copy()) }
    val dirty = draft.copy(running = q.running) != q

    SubScreen(tr("Scheduler"), onBack) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                queues.forEach { qq -> FilterChip(selected = qq.name == q.name, onClick = { current = qq.name }, label = { Text(tr(qq.name) + if (qq.running) " ▶" else "") }) }
                TextButton(onClick = { naming = "" }) { Text("+ " + tr("New queue")) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                if (q.running) Button(onClick = { manager.stopQueue(q.name) }) { Text(tr("Stop now")) }
                else Button(onClick = { manager.startQueue(q.name) }) { Text(tr("Start now")) }
                if (!q.builtin) {
                    OutlinedButton(onClick = { naming = q.name }) { Text(tr("Rename")) }
                    OutlinedButton(onClick = { manager.deleteQueue(q.name); current = QueueDef.MAIN }) { Text(tr("Delete")) }
                }
            }

            SectionHeader("Schedule")
            SwitchRow("Start download at", draft.schedule.startEnabled) { draft = draft.copy(schedule = draft.schedule.copy(startEnabled = it)) }
            TimeField(draft.schedule.startAt) { draft = draft.copy(schedule = draft.schedule.copy(startAt = it)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = draft.schedule.once, onCheckedChange = { draft = draft.copy(schedule = draft.schedule.copy(once = it)) })
                Text(tr("Once"))
            }
            if (!draft.schedule.once) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    DAYS.forEachIndexed { i, d ->
                        FilterChip(selected = draft.schedule.days[i], onClick = {
                            draft = draft.copy(schedule = draft.schedule.copy(days = draft.schedule.days.toMutableList().also { it[i] = !it[i] }))
                        }, label = { Text(tr(d)) })
                    }
                }
            }
            SwitchRow("Stop download at", draft.schedule.stopEnabled) { draft = draft.copy(schedule = draft.schedule.copy(stopEnabled = it)) }
            TimeField(draft.schedule.stopAt) { draft = draft.copy(schedule = draft.schedule.copy(stopAt = it)) }

            SectionHeader("Queue")
            Text(tr("Download files at the same time") + ": ${draft.filesAtOnce}")
            Slider(value = draft.filesAtOnce.toFloat(), onValueChange = { draft = draft.copy(filesAtOnce = it.roundToInt().coerceIn(1, 16)) }, valueRange = 1f..16f, steps = 14)
            SwitchRow("Number of retries for each failed file", draft.schedule.retriesEnabled) { draft = draft.copy(schedule = draft.schedule.copy(retriesEnabled = it)) }
            if (draft.schedule.retriesEnabled) {
                Slider(value = draft.schedule.retries.toFloat(), onValueChange = { draft = draft.copy(schedule = draft.schedule.copy(retries = it.roundToInt().coerceIn(1, 99))) }, valueRange = 1f..99f)
                Text("${draft.schedule.retries}")
            }
            ChoiceRow("When done", draft.schedule.whenDone, WhenDone.entries.toList(), { tr(it.label) }) { draft = draft.copy(schedule = draft.schedule.copy(whenDone = it)) }

            val badTime = (draft.schedule.startEnabled && Schedule.minutes(draft.schedule.startAt) == null) || (draft.schedule.stopEnabled && Schedule.minutes(draft.schedule.stopAt) == null)
            if (badTime) Text(tr("Enter times as HH:MM, e.g. 23:00"), color = MaterialTheme.colorScheme.error)
            Button(enabled = dirty && !badTime, onClick = { manager.saveQueue(draft, q.name) }) { Text(tr("Apply")) }
            if ((draft.schedule.startEnabled || draft.schedule.stopEnabled) && !Scheduler.canExact(context)) {
                Text(tr("Without \"Alarms & reminders\" access Android may start or stop the queue up to an hour late."), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    if (android.os.Build.VERSION.SDK_INT >= 31) runCatching {
                        context.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:" + context.packageName)))
                    }
                }) { Text(tr("Allow exact alarms")) }
            }

            SectionHeader("Files in this queue")
            val members = items.filter { it.queue == q.name }.sortedBy { it.meta.queueOrder }
            if (members.isEmpty()) Text(tr("Add downloads with \"Download Later\" or Move to queue."), style = MaterialTheme.typography.bodySmall)
            members.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(m.fileName, maxLines = 1)
                        Text(statusText(context, m) + "  " + sizeText(m), style = MaterialTheme.typography.labelSmall, color = LocalHydra.current.dim)
                    }
                    TextButton(onClick = { manager.moveInQueue(m.id, -1) }) { Text("▲") }
                    TextButton(onClick = { manager.moveInQueue(m.id, 1) }) { Text("▼") }
                    TextButton(onClick = { manager.moveToQueue(listOf(m.id), null) }) { Text("✕") }
                }
            }
            Spacer(Modifier.height(40.dp))
        }
    }

    naming?.let { old ->
        var text by remember { mutableStateOf(old) }
        AlertDialog(
            onDismissRequest = { naming = null },
            title = { Text(tr(if (old.isEmpty()) "New queue" else "Rename")) },
            text = { TextRow("Name", text) { text = it } },
            confirmButton = {
                TextButton(enabled = text.isNotBlank() && queues.none { it.name.equals(text.trim(), true) && it.name != old }, onClick = {
                    val name = text.trim()
                    if (old.isEmpty()) manager.saveQueue(QueueDef(name)) else manager.saveQueue(q.copy(name = name), old)
                    current = name
                    naming = null
                }) { Text(tr("OK")) }
            },
            dismissButton = { TextButton(onClick = { naming = null }) { Text(tr("Cancel")) } },
        )
    }
}

@Composable
private fun TimeField(value: String, onChange: (String) -> Unit) {
    TextRow("(HH:MM)", value) { onChange(it.filter { c -> c.isDigit() || c == ':' }.take(5)) }
}

/** Desktop View > Logs. */
@Composable
fun LogScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lines by AppLog.flow.collectAsState()
    var level by remember { mutableStateOf("I") }
    var engine by remember { mutableStateOf(true) }
    val order = listOf("E", "W", "I", "D", "T")
    val shown = lines.filter { order.indexOf(it.level).let { i -> i >= 0 && i <= order.indexOf(level) } && (engine || it.source == "app") }
    val state = rememberLazyListState()
    LaunchedEffect(shown.size) { if (shown.isNotEmpty()) state.scrollToItem(shown.lastIndex) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch(Dispatchers.IO) { runCatching { context.contentResolver.openOutputStream(uri)!!.use { it.write(AppLog.text().toByteArray()) } } }
    }
    SubScreen(tr("Logs"), onBack, actions = {
        IconButton(onClick = { copyText(context, "HydraNG log", shown.joinToString("\n") { it.format() }) }) { Icon(Icons.Filled.ContentCopy, tr("Copy")) }
        IconButton(onClick = {
            runCatching { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, AppLog.text()), context.tr("Share"))) }
        }) { Icon(Icons.Filled.Share, tr("Share")) }
        IconButton(onClick = { save.launch("hydrang-log.txt") }) { Icon(Icons.Filled.Save, tr("Save")) }
        IconButton(onClick = { AppLog.clear() }) { Icon(Icons.Filled.DeleteOutline, tr("Clear")) }
    }) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("E" to "Errors", "W" to "Warnings", "I" to "Information", "D" to "Debug", "T" to "Trace").forEach { (k, l) ->
                    FilterChip(selected = level == k, onClick = { level = k }, label = { Text(tr(l)) })
                }
                FilterChip(selected = engine, onClick = { engine = !engine }, label = { Text(tr("Engine")) })
            }
            Hairline()
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp), state = state) {
                items(shown) { l ->
                    Text(
                        l.format(), fontFamily = FontFamily.Monospace, fontSize = MonoSize,
                        color = when (l.level) {
                            "E" -> MaterialTheme.colorScheme.error
                            "W" -> androidx.compose.ui.graphics.Color(0xFFB7791F)
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.padding(vertical = 1.dp),
                    )
                }
            }
        }
    }
}

/** Desktop Help > About, plus the licences and notices. */
@Composable
fun AboutScreen(manager: DownloadManager, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var update by remember { mutableStateOf<String?>(null) }
    SubScreen(tr("About HydraNG"), onBack) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(R.drawable.hydra_logo), null, Modifier.size(96.dp))
            Text("HydraNG", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(tr("Version") + " ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            Text(tr("Engine") + ": libhydra ${manager.engineVersion}", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Text(tr("An Android download manager built on the Hydra download engine."), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                OutlinedButton(onClick = {
                    scope.launch { update = kotlinx.coroutines.withContext(Dispatchers.IO) { Updates.check(BuildConfig.VERSION_NAME) }.message }
                }) { Text(tr("Check for updates")) }
                OutlinedButton(onClick = { openUrl(context, "https://github.com/${Updates.REPO}") }) { Text("GitHub") }
            }
            update?.let { Text(it) }
            Column(Modifier.fillMaxWidth()) {
                SectionHeader("Licences and notices")
                NOTICES.forEach { (name, text) ->
                    Text(name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp))
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private val NOTICES = listOf(
    "HydraNG" to "The HydraNG Android app and its JNI bridge (crates/hydra-jni) link only permissively licensed code. " +
        "Source: https://github.com/giddyargusfish/hydra-android",
    "libhydra (hya-ffi, hya-core, hya-net)" to "Copyright (c) Javad Rajabzadeh and contributors. Licensed under the MIT License or the Apache License 2.0, at your option.",
    "Hydra logo" to "The Hydra logo is from the Hydra project (github.com/ja7ad/hydra).",
    "Rust crates" to "jni, tokio, rustls, ring, and other crates linked into libhydrang.so are licensed under MIT, Apache-2.0, ISC, BSD or similar permissive licences; see THIRD-PARTY-NOTICES.md in the source repository.",
    "AndroidX, Jetpack Compose, Material icons" to "Copyright The Android Open Source Project. Licensed under the Apache License 2.0.",
    "Kotlin, kotlinx.coroutines" to "Copyright JetBrains s.r.o. and contributors. Licensed under the Apache License 2.0.",
    "MIT License" to "Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the \"Software\"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions: The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software. THE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED.",
    "Apache License 2.0" to "Licensed under the Apache License, Version 2.0 (the \"License\"); you may not use this file except in compliance with the License. You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an \"AS IS\" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.",
)
