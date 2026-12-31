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

        private val magnet = Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        private val refused = listOf("javascript:", "data:", "file:", "content:", "intent:")

        fun parse(shared: CharSequence?): SharedText {
            var text = shared?.toString()?.trim().orEmpty()
            // A script or local address is never a download, whatever it contains.
            if (text.isEmpty() || refused.any { text.startsWith(it, ignoreCase = true) }) return None
            if (text.length > MAX_CHARS) {
                // Cut between words, so no link is taken half.
                val cut = text.take(MAX_CHARS)
                text = if (text[MAX_CHARS].isWhitespace()) cut else cut.dropLastWhile { !it.isWhitespace() }
            }
            val magnetLink = magnet.find(text)?.value
            // A magnet's own tracker addresses are not downloads.
            val links = Batch.extractUrls(magnet.replace(text, " ")).filter { it.substringAfter("://").isNotEmpty() }
            return when {
                links.size > 1 -> Many(links.joinToString("\n"))
                links.size == 1 -> Single(links[0])
                magnetLink != null -> Single(magnetLink)
                else -> None
            }
        }
    }
}
