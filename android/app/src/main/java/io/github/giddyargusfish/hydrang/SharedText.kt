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

        private val magnet = Regex("magnet:\\?[^\\s<>]+", RegexOption.IGNORE_CASE)
        // Not inside a longer scheme: sftp:// is not an ftp:// link.
        private val web = Regex("(?<![A-Za-z0-9])(https?|ftp)://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        // Spaces and invisible marks that \s does not cover.
        private val oddSpace = Regex("[\\u00A0\\u2000-\\u200B\\u2028\\u2029\\u202F\\u2060\\u3000\\uFEFF]")
        private val joined = Regex("[,;](?=(https?|ftp)://|magnet:\\?)", RegexOption.IGNORE_CASE)
        private val refused = listOf("javascript:", "data:", "file:", "content:", "intent:")
        private const val TAIL = ".,;:!?\"'\u2026\u3002\uFF01\uFF1F\u3001\uFF0C\u00BB\u201D\u2019"

        /** Drops punctuation of the surrounding sentence. A closing bracket stays if the link opened it. */
        private fun tidy(link: String): String {
            // Closers without an opener, per bracket kind; counted once, so a long run stays cheap.
            var round = link.count { it == ')' } - link.count { it == '(' }
            var square = link.count { it == ']' } - link.count { it == '[' }
            var curly = link.count { it == '}' } - link.count { it == '{' }
            var end = link.length
            while (end > 0) {
                val extra = when (val c = link[end - 1]) {
                    ')' -> round-- > 0
                    ']' -> square-- > 0
                    '}' -> curly-- > 0
                    else -> c in TAIL
                }
                if (!extra) break
                end--
            }
            return link.substring(0, end)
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
            // A magnet inside a web link's query is part of that link, not a magnet of its own.
            // Both kinds of match come in order, so one pass over each is enough.
            val webRanges = web.findAll(text).map { it.range }.iterator()
            var around: IntRange? = null
            val magnets = magnet.findAll(text).filter { m ->
                while ((around == null || around!!.last < m.range.first) && webRanges.hasNext()) around = webRanges.next()
                around?.let { m.range.first > it.first && m.range.first <= it.last } != true
            }.toList()
            val magnetLink = magnets.firstOrNull()?.value?.let(::tidy)
            // A magnet's own tracker addresses are not downloads.
            val rest = StringBuilder(text)
            magnets.forEach { m -> for (i in m.range) rest.setCharAt(i, ' ') }
            val links = web.findAll(rest).map { tidy(it.value) }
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
