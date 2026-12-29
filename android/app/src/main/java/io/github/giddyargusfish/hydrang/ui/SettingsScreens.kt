package io.github.giddyargusfish.hydrang.ui

import androidx.compose.foundation.layout.Arrangement
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.giddyargusfish.hydrang.LayoutMode
import io.github.giddyargusfish.hydrang.Palette
import io.github.giddyargusfish.hydrang.ThemeMode
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.giddyargusfish.hydrang.AppSettings
import io.github.giddyargusfish.hydrang.DownloadManager
import io.github.giddyargusfish.hydrang.YtdlpChannel
import io.github.giddyargusfish.hydrang.tr
import io.github.giddyargusfish.hydrang.video.VideoRuntime
import io.github.giddyargusfish.hydrang.video.YtdlpUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A settings page: title bar, then one scrolling column. */
@Composable
fun SettingsPage(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    SubScreen(tr(title), onBack) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            content()
            Spacer(Modifier.height(48.dp))
        }
    }
}

/** Settings > YouTube: yt-dlp defaults for video-site downloads and yt-dlp updates. */
@Composable
fun YouTubeSettingsScreen(manager: DownloadManager, onBack: () -> Unit) {
    val s by manager.settings.collectAsState()
    val set: (AppSettings) -> Unit = { manager.updateSettings(it) }
    SettingsPage("YouTube", onBack) { YouTubeSettings(s, set) }
}

@Composable
fun YouTubeSettings(s: AppSettings, set: (AppSettings) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    SectionHeader("Default quality")
    ChoiceRow("Quality", s.ytQuality, VIDEO_QUALITIES, { qualityLabel(it) }) { set(s.copy(ytQuality = it)) }
    ChoiceRow("Video container", s.ytFormat, listOf("mp4", "mkv", "webm"), { it }) { set(s.copy(ytFormat = it)) }
    ChoiceRow("Audio-only format", s.ytAudioFormat, listOf("m4a", "mp3", "opus"), { it }) { set(s.copy(ytAudioFormat = it)) }
    SwitchRow("Download whole playlists", s.ytPlaylist, "Off: only the video the link points to") { set(s.copy(ytPlaylist = it)) }
    ChoiceRow("Fragments at once", s.ytFragments, listOf(1, 2, 4, 6, 8, 12, 16), { "$it" }) { set(s.copy(ytFragments = it)) }

    SectionHeader("Subtitles")
    SwitchRow("Download subtitles", s.ytSubtitles) { set(s.copy(ytSubtitles = it)) }
    SwitchRow("Include automatic captions", s.ytAutoSubs, enabled = s.ytSubtitles) { set(s.copy(ytAutoSubs = it)) }
    SwitchRow("Embed subtitles in the video", s.ytEmbedSubs, enabled = s.ytSubtitles) { set(s.copy(ytEmbedSubs = it)) }
    TextRow("Subtitle languages (e.g. en.*,de)", s.ytSubLangs) { set(s.copy(ytSubLangs = it.trim())) }

    SectionHeader("Post-processing (ffmpeg)")
    SwitchRow("Embed thumbnail", s.ytEmbedThumb) { set(s.copy(ytEmbedThumb = it)) }
    SwitchRow("Embed metadata (title, artist, chapters)", s.ytEmbedMeta) { set(s.copy(ytEmbedMeta = it)) }
    SwitchRow("Remove sponsor segments (SponsorBlock)", s.ytSponsorBlock) { set(s.copy(ytSponsorBlock = it)) }
    if (s.ytSponsorBlock) TextRow("SponsorBlock categories", s.ytSponsorCats) { set(s.copy(ytSponsorCats = it.trim())) }

    SectionHeader("yt-dlp")
    Text(
        tr("Installed version") + ": " + (VideoRuntime.installedVersion(context) ?: tr("bundled")),
        style = MaterialTheme.typography.bodyMedium,
    )
    VideoRuntime.initError?.let { Text(tr("Video engine error") + ": " + it, color = MaterialTheme.colorScheme.error) }
    ChoiceRow("Update channel", s.ytChannel, YtdlpChannel.entries.toList(), { tr(it.label) }) { set(s.copy(ytChannel = it)) }
    SwitchRow("Update yt-dlp automatically", s.ytAutoUpdate, "Checks at most once a day, before a video download") { set(s.copy(ytAutoUpdate = it)) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
        Button(enabled = !busy, onClick = {
            busy = true
            status = context.tr("Checking…")
            scope.launch {
                val r = withContext(Dispatchers.IO) { runCatching { YtdlpUpdater.update(context, s.ytChannel) } }
                busy = false
                status = r.fold({ it.message }, { context.tr("Update failed") + ": " + (it.message ?: it.javaClass.simpleName) })
            }
        }) { Text(tr("Update yt-dlp now")) }
        OutlinedButton(enabled = !busy, onClick = {
            busy = true
            status = context.tr("Reinstalling…")
            scope.launch {
                val r = withContext(Dispatchers.IO) { runCatching { YtdlpUpdater.update(context, s.ytChannel, force = true) } }
                busy = false
                status = r.fold({ it.message }, { context.tr("Update failed") + ": " + (it.message ?: it.javaClass.simpleName) })
            }
        }) { Text(tr("Reinstall")) }
    }
    status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Text(
        tr("Updates are downloaded from the yt-dlp GitHub releases and verified with yt-dlp's release signing key before they replace the bundled copy."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** One bundled component and its licence. */
data class Notice(val name: String, val licence: String, val url: String, val text: String)

/** Third-party components in the HydraNG APK. */
val THIRD_PARTY = listOf(
    Notice("HydraNG", "GPL-3.0-or-later", "https://github.com/giddyargusfish/hydra-android",
        "The HydraNG Android app is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. It is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE."),
    Notice("libhydra (hya-ffi, hya-core, hya-net, hya-stream)", "MIT OR Apache-2.0", "https://github.com/ja7ad/hydra",
        "Copyright (c) Javad Rajabzadeh and contributors. The download engine and its JNI bridge (libhydrang.so) contain only permissively licensed code."),
    Notice("Rust crates in libhydrang.so", "MIT / Apache-2.0 / ISC / BSD", "https://github.com/giddyargusfish/hydra-android/blob/main/THIRD-PARTY-NOTICES.md",
        "jni, tokio, rustls, ring, webpki-roots and other crates; see THIRD-PARTY-NOTICES.md in the source repository."),
    Notice("youtubedl-android", "GPL-3.0", "https://github.com/JunkFood02/youtubedl-android",
        "Copyright yausername, JunkFood02 and contributors. Packages Python, yt-dlp, QuickJS and ffmpeg for Android."),
    Notice("yt-dlp", "Unlicense", "https://github.com/yt-dlp/yt-dlp", "Public-domain dedication (The Unlicense)."),
    Notice("Python", "PSF-2.0", "https://www.python.org/", "Copyright (c) Python Software Foundation. Python Software Foundation License Version 2."),
    Notice("ffmpeg / ffprobe", "GPL-3.0 (this build)", "https://ffmpeg.org/",
        "FFmpeg is licensed under the LGPL-2.1-or-later; the build shipped by youtubedl-android enables GPL components, so it is distributed under the GPL."),
    Notice("QuickJS", "MIT", "https://bellard.org/quickjs/", "Copyright (c) Fabrice Bellard and Charlie Gordon."),
    Notice("mutagen", "GPL-2.0-or-later", "https://github.com/quodlibet/mutagen", "Used by yt-dlp to embed thumbnails and metadata."),
    Notice("certifi", "MPL-2.0", "https://github.com/certifi/python-certifi", "Mozilla's CA bundle for Python."),
    Notice("Brotli, websockets, pycryptodomex, requests, urllib3 (yt-dlp extras, when bundled)", "MIT / BSD / Apache-2.0", "https://github.com/yt-dlp/yt-dlp#dependencies",
        "Optional yt-dlp dependencies as packaged by youtubedl-android."),
    Notice("libtorrent4j", "MIT", "https://github.com/aldenml/libtorrent4j", "Copyright (c) Alden Torres. Java bindings for libtorrent."),
    Notice("libtorrent (rasterbar)", "BSD-3-Clause", "https://libtorrent.org/", "Copyright (c) Arvid Norberg and contributors."),
    Notice("Boost, OpenSSL (inside libtorrent4j)", "BSL-1.0 / Apache-2.0", "https://www.boost.org/", "Boost Software License 1.0; OpenSSL under the Apache License 2.0."),
    Notice("Jackson, Apache Commons IO/Compress", "Apache-2.0", "https://github.com/FasterXML/jackson", "Used by youtubedl-android."),
    Notice("AndroidX, Jetpack Compose, Material icons", "Apache-2.0", "https://developer.android.com/jetpack", "Copyright The Android Open Source Project."),
    Notice("Kotlin, kotlinx.coroutines", "Apache-2.0", "https://kotlinlang.org/", "Copyright JetBrains s.r.o. and contributors."),
    Notice("Hydra logo", "from the Hydra project", "https://github.com/ja7ad/hydra", "The launcher icon is the Hydra project's logo."),
)

/** Help > About > Third-party notices. */
@Composable
fun NoticesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    SettingsPage("Third-party notices", onBack) {
        Text(
            tr("HydraNG is distributed under the GNU GPL version 3 or later. Its source code, and the source of every GPL component below, is available from the links shown."),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 12.dp),
        )
        THIRD_PARTY.forEach { n ->
            Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Text(n.name, style = MaterialTheme.typography.titleSmall)
                Text(n.licence, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(n.text, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { openUrl(context, n.url) }) { Text(n.url, style = MaterialTheme.typography.labelSmall) }
            }
        }
        TextButton(onClick = { openUrl(context, "https://www.gnu.org/licenses/gpl-3.0.html") }) { Text(tr("Read the GNU GPL v3")) }
    }
}

/** Options: the settings hub (General, Torrents, YouTube, Appearance, About). */
@Composable
fun SettingsHubScreen(onOpen: (Screen) -> Unit, onBack: () -> Unit) {
    SettingsPage("Options", onBack) {
        HubRow("General", "Downloads, connections, saving, proxy, sounds, permissions, backup", Icons.Filled.Tune) { onOpen(Screen.Options) }
        HubRow("Torrents", "DHT, encryption, peers, speed, seeding", Icons.Filled.Hub) { onOpen(Screen.Torrents) }
        HubRow("YouTube", "Quality, subtitles, SponsorBlock, yt-dlp updates", Icons.Filled.SmartDisplay) { onOpen(Screen.YouTube) }
        HubRow("Appearance", "Theme, palette, Dynamic Color, scale, toolbar, columns", Icons.Filled.Palette) { onOpen(Screen.Appearance) }
        HubRow("About", "Version, licences, third-party notices", Icons.Filled.Info) { onOpen(Screen.About) }
    }
}

@Composable
private fun HubRow(title: String, subtitle: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(tr(title), style = MaterialTheme.typography.titleMedium)
            Text(tr(subtitle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Filled.ChevronRight, null)
    }
    Hairline()
}

/** Settings > Appearance. */
@Composable
fun AppearanceSettingsScreen(manager: DownloadManager, onOpen: (Screen) -> Unit, onBack: () -> Unit) {
    val s by manager.settings.collectAsState()
    val set: (AppSettings) -> Unit = { manager.updateSettings(it) }
    var dialog by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    SettingsPage("Appearance", onBack) {
        SectionHeader("Theme")
        ChoiceRow("Theme", s.theme, ThemeMode.entries.toList(), { tr(it.label) }) { set(s.copy(theme = it)) }
        SwitchRow(
            "Dynamic Color", s.dynamicColor,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "Use colours from your wallpaper" else "Needs Android 12 or later",
            enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        ) { set(s.copy(dynamicColor = it)) }
        Text(tr("Palette"), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            Palette.entries.forEach { p ->
                val c = hydraColors(LocalHydra.current.dark, p).accent
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(enabled = !s.dynamicColor) { set(s.copy(palette = p)) }) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(c)
                            .border(if (s.palette == p) 3.dp else 0.dp, MaterialTheme.colorScheme.onSurface, CircleShape),
                    )
                    Text(tr(p.label), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        SectionHeader("Size")
        ChoiceRow("Scale", SCALES.minByOrNull { kotlin.math.abs(it - s.uiScale) } ?: 1f, SCALES, { "${(it * 100).toInt()}%" }) { set(s.copy(uiScale = it)) }
        SectionHeader("Main window")
        ChoiceRow("Layout", s.layout, LayoutMode.entries.toList(), { tr(it.label) }) { set(s.copy(layout = it)) }
        SwitchRow("Show categories button", s.showCategoriesButton) { set(s.copy(showCategoriesButton = it)) }
        SwitchRow("Show toolbar text", s.toolbarLabels) { set(s.copy(toolbarLabels = it)) }
        TextButton(onClick = { dialog = "toolbar" }) { Text(tr("Customize Toolbar")) }
        TextButton(onClick = { dialog = "columns" }) { Text(tr("Columns")) }
        TextButton(onClick = { openLanguageSettings(context) }) { Text(tr("Language")) }
    }
    when (dialog) {
        "toolbar" -> CustomizeToolbarDialog(s, set) { dialog = null }
        "columns" -> ColumnsDialog(s, set) { dialog = null }
    }
}
