// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 HydraNG contributors
//
// What a piece of shared text asks HydraNG to download. No Android imports,
// so it is covered by plain JVM unit tests (app/src/test).

package io.github.giddyargusfish.hydrang

sealed class SharedText {
    /** One web, FTP or magnet link. */
    data class Single(val url: String) : SharedText()

    /** Several web or FTP links; [text] holds them one per line. */
    data class Many(val text: String) : SharedText()

    /** Nothing that can be downloaded. */
    object None : SharedText()

    companion object {
        /** Far more than any real list of links; keeps a huge share from stalling the app. */
        const val MAX_CHARS = 100_000

        // Not right after = & or /, so a magnet inside a web link's query stays part of that link.
        private val magnet = Regex("(?<![=&/])magnet:\\?[^\\s<>]+", RegexOption.IGNORE_CASE)
        // Not inside a longer scheme: sftp:// is not an ftp:// link.
        private val web = Regex("(?<![A-Za-z0-9])(https?|ftp)://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        // Spaces and invisible marks that \s does not cover.
        private val oddSpace = Regex("[\\u00A0\\u2000-\\u200B\\u2028\\u2029\\u202F\\u2060\\u3000\\uFEFF]")
        private val joined = Regex("[,;](?=(https?|ftp)://|magnet:\\?)", RegexOption.IGNORE_CASE)
        private val refused = listOf("javascript:", "data:", "file:", "content:", "intent:")
        private const val TAIL = ".,;:!?\"'\u2026\u3002\uFF01\uFF1F\u3001\uFF0C\u00BB\u201D\u2019"

        /** Drops punctuation of the surrounding sentence. A closing bracket stays if the link opened it. */
        private fun tidy(link: String): String {
            var end = link.length
            while (end > 0) {
                val c = link[end - 1]
                val open = when (c) { ')' -> '('; ']' -> '['; '}' -> '{'; else -> null }
                val extra = if (open == null) c in TAIL
                else link.take(end).count { it == c } > link.take(end).count { it == open }
                if (!extra) break
                end--
            }
            return link.take(end)
        }

        fun parse(shared: CharSequence?): SharedText {
            var text = shared?.toString()?.replace(oddSpace, " ")?.trim().orEmpty()
            // A script or local address is never a download, whatever it contains.
            if (text.isEmpty() || refused.any { text.startsWith(it, ignoreCase = true) }) return None
            if (text.length > MAX_CHARS) {
                // Cut between words, so no link is taken half.
                val cut = text.take(MAX_CHARS)
                text = if (text[MAX_CHARS].isWhitespace()) cut else cut.dropLastWhile { !it.isWhitespace() }
            }
            text = joined.replace(text, " ")
            val magnetLink = magnet.find(text)?.value?.let(::tidy)
            // A magnet's own tracker addresses are not downloads.
            val links = web.findAll(magnet.replace(text, " ")).map { tidy(it.value) }
                .filter { url -> url.substringAfter("://").takeWhile { it !in "/?#" }.isNotEmpty() }
                .distinct().toList()
            return when {
                links.size > 1 -> Many(links.joinToString("\n"))
                // Beside one web link (often just the page it came from), the magnet wins.
                magnetLink != null -> Single(magnetLink)
                links.size == 1 -> Single(links[0])
                else -> None
            }
        }
    }
}
