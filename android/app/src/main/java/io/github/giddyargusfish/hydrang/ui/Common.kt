package io.github.giddyargusfish.hydrang.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import io.github.giddyargusfish.hydrang.DownloadItem
import io.github.giddyargusfish.hydrang.JobState
import io.github.giddyargusfish.hydrang.formatBytes
import io.github.giddyargusfish.hydrang.formatEta
import io.github.giddyargusfish.hydrang.tr
import java.io.File
import java.text.DateFormat
import java.util.Date

@Composable
fun SectionHeader(text: String) {
    Text(
        tr(text),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 18.dp, bottom = 6.dp),
    )
}

@Composable
fun SwitchRow(title: String, checked: Boolean, subtitle: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(tr(title), style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(tr(subtitle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** A labelled value that opens a menu of choices. */
@Composable
fun <T> ChoiceRow(title: String, value: T, choices: List<T>, label: @Composable (T) -> String, onChange: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(tr(title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(label(value), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { c ->
                DropdownMenuItem(text = { Text(label(c)) }, onClick = { open = false; onChange(c) })
            }
        }
    }
}

@Composable
fun TextRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    number: Boolean = false,
    password: Boolean = false,
    singleLine: Boolean = true,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(tr(label)) },
        singleLine = singleLine,
        modifier = modifier.padding(vertical = 4.dp),
        keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Number else if (password) KeyboardType.Password else KeyboardType.Text),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
    )
}

/** Desktop-style "label: value" line in Properties. */
@Composable
fun InfoLine(label: String, value: String, valueColor: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(tr(label), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(132.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = valueColor, modifier = Modifier.weight(1f))
    }
}

@Composable
fun Hairline() = HorizontalDivider(color = LocalHydra.current.grid, thickness = 1.dp)

/** Segment bar: completed vs total ranges, the phone's take on the desktop's per-connection bar. */
@Composable
fun SegmentBar(item: DownloadItem, modifier: Modifier = Modifier) {
    val c = LocalHydra.current
    val total = item.totalRanges.toInt().coerceIn(0, 64)
    val done = if (item.totalRanges > 0) ((item.completedRanges.toDouble() / item.totalRanges) * total).toInt() else 0
    Row(modifier.height(10.dp).clip(MaterialTheme.shapes.extraSmall).background(c.chunkTrack), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
        if (total == 0) {
            Box(Modifier.weight(1f).height(10.dp).background(c.chunkTrack))
        } else {
            for (i in 0 until total) {
                Box(Modifier.weight(1f).height(10.dp).background(if (i < done || item.isFinished) c.chunk else c.chunkTrack))
            }
        }
    }
}

@Composable
fun Dot(color: Color) = Box(Modifier.size(8.dp).clip(MaterialTheme.shapes.extraLarge).background(color))

/** Status text as on the desktop table. */
fun statusText(context: Context, item: DownloadItem): String = when {
    item.saving -> context.tr("Saving…")
    item.state == JobState.COMPLETED -> context.tr("Complete")
    item.linkExpired -> context.tr("Link expired")
    item.blockedByQuota -> context.tr("Quota reached")
    item.pauseReason.isNotBlank() && !item.state.isActive -> item.pauseReason
    item.waitingForNetwork -> context.tr("Waiting for network")
    item.state == JobState.DOWNLOADING -> if (item.total > 0) String.format("%.1f%%", item.fraction * 100) else context.tr("Receiving data…")
    item.state == JobState.RESOLVING -> context.tr("Connecting…")
    item.state == JobState.VERIFYING -> context.tr("Verifying…")
    item.state == JobState.QUEUED -> context.tr("Queued")
    item.state == JobState.FAILED && item.wanted -> context.tr("Retrying…")
    item.state == JobState.FAILED -> context.tr("Error")
    item.state == JobState.PAUSED && item.wanted -> context.tr("Resuming…")
    item.state == JobState.PAUSED -> context.tr("Stopped")
    item.state == JobState.CANCELLED -> context.tr("Stopped")
    item.state == JobState.CREATED && item.queue != null -> context.tr("Queued")
    else -> context.tr("Waiting")
}

fun sizeText(item: DownloadItem): String = when {
    item.total > 0 -> formatBytes(item.total)
    item.downloaded > 0 -> formatBytes(item.downloaded)
    else -> ""
}

fun rateText(item: DownloadItem): String = if (item.state == JobState.DOWNLOADING && item.bytesPerSecond > 0) formatBytes(item.bytesPerSecond) + "/s" else ""

fun etaText(item: DownloadItem): String = if (item.state == JobState.DOWNLOADING) formatEta(item.etaSeconds).removeSuffix(" left") else ""

fun dateText(ms: Long): String = if (ms <= 0) "" else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

fun lastTryText(item: DownloadItem): String = dateText(maxOf(item.meta.lastTryAt, item.startedAtMs, item.finishedAtMs.takeIf { item.isFinished } ?: 0))

fun copyText(context: Context, label: String, text: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, context.tr("Copied"), Toast.LENGTH_SHORT).show()
}

fun fileUri(context: Context, item: DownloadItem): Uri? =
    item.savedUri?.let(Uri::parse) ?: runCatching {
        val f = File(item.outputPath)
        if (!f.exists()) null else FileProvider.getUriForFile(context, "${context.packageName}.files", f)
    }.getOrNull()

private fun mime(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"

fun openFile(context: Context, item: DownloadItem) {
    val uri = fileUri(context, item) ?: run {
        Toast.makeText(context, context.tr("The file is no longer there"), Toast.LENGTH_SHORT).show()
        return
    }
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime(item.fileName)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(intent, context.tr("Open with")))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, context.tr("No app can open this file"), Toast.LENGTH_SHORT).show()
    }
}

fun shareFile(context: Context, item: DownloadItem) {
    val uri = fileUri(context, item)
    val intent = if (uri != null) {
        Intent(Intent.ACTION_SEND).setType(mime(item.fileName)).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } else {
        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, item.url)
    }
    runCatching { context.startActivity(Intent.createChooser(intent, context.tr("Share"))) }
}

/** Opens the folder holding finished files in the system Files app (best effort). */
fun openFolder(context: Context, item: DownloadItem?, treeUri: String) {
    val attempts = buildList {
        if (treeUri.isNotBlank()) {
            val tree = Uri.parse(treeUri)
            add(Intent(Intent.ACTION_VIEW).setDataAndType(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)), DocumentsContract.Document.MIME_TYPE_DIR))
        }
        val sub = if (item != null) "%2F" + Uri.encode(item.category) else ""
        add(
            Intent(Intent.ACTION_VIEW).setDataAndType(
                Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2FHydraNG$sub"),
                DocumentsContract.Document.MIME_TYPE_DIR,
            ),
        )
        add(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
    }
    for (i in attempts) {
        try {
            context.startActivity(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Throwable) {
        }
    }
    Toast.makeText(context, context.tr("No file manager found"), Toast.LENGTH_SHORT).show()
}

fun openUrl(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

val MonoSize = 12.sp
