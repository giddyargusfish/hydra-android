package io.github.giddyargusfish.hydrang

import java.net.URI

/**
 * Link-type "Auto": which links go to yt-dlp. A short list of the big video
 * sites by host; anything else with a file-looking path stays a plain
 * download. The user can always force a type in the Add dialog.
 */
object VideoSites {
    private val hosts = listOf(
        "youtube.com", "youtu.be", "youtube-nocookie.com", "music.youtube.com", "vimeo.com", "dailymotion.com", "dai.ly",
        "twitch.tv", "tiktok.com", "instagram.com", "facebook.com", "fb.watch", "x.com", "twitter.com", "reddit.com",
        "v.redd.it", "soundcloud.com", "bandcamp.com", "bilibili.com", "b23.tv", "nicovideo.jp", "rumble.com",
        "odysee.com", "streamable.com", "vk.com", "ok.ru", "peertube.tv", "mixcloud.com", "archive.org", "ted.com",
        "bbc.co.uk", "arte.tv", "9gag.com", "imgur.com", "pinterest.com", "kick.com", "loom.com", "coub.com",
    )
    private val fileExt = Regex("\\.(zip|rar|7z|gz|xz|bz2|tar|iso|img|exe|msi|apk|dmg|deb|rpm|pdf|bin|torrent|mp3|flac|jpg|png)$", RegexOption.IGNORE_CASE)

    fun matches(url: String): Boolean {
        val u = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val host = (u.host ?: return false).lowercase().removePrefix("www.").removePrefix("m.")
        if (hosts.none { host == it || host.endsWith(".$it") }) return false
        return !fileExt.containsMatchIn(u.path ?: "")
    }

    fun isMagnet(text: String) = text.trim().startsWith("magnet:?", ignoreCase = true)

    fun isTorrentUrl(text: String): Boolean {
        val t = text.trim().lowercase()
        return (t.startsWith("http://") || t.startsWith("https://")) && t.substringBefore('?').substringBefore('#').endsWith(".torrent")
    }
}
