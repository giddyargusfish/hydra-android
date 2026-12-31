// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 HydraNG contributors

package io.github.giddyargusfish.hydrang

import org.junit.Assert.assertEquals
import org.junit.Test

class SharedTextTest {
    private fun one(url: String) = SharedText.Single(url)

    @Test
    fun findsTheLinkAmongOtherWords() {
        assertEquals(one("https://a.example/f.zip"), SharedText.parse("Look at this:\n  https://a.example/f.zip.\nthanks"))
        assertEquals(one("https://a.example/f?x=1,2&y=%20z"), SharedText.parse("https://a.example/f?x=1,2&y=%20z"))
        assertEquals(one("ftp://a.example/f.iso"), SharedText.parse("ftp://a.example/f.iso"))
    }

    @Test
    fun severalLinksBecomeAListWithoutRepeats() {
        assertEquals(one("https://a.example/1"), SharedText.parse("https://a.example/1 https://a.example/1"))
        assertEquals(SharedText.Many("https://a.example/1\nhttps://a.example/2"),
            SharedText.parse("https://a.example/1\nhttps://a.example/2\nhttps://a.example/1"))
    }

    @Test
    fun magnetLinksKeepTheirTrackers() {
        val link = "magnet:?xt=urn:btih:0123456789abcdef&tr=http://tracker.example/announce"
        assertEquals(one(link), SharedText.parse("Get it: $link"))
    }

    @Test
    fun refusesWhatIsNotADownload() {
        listOf(null, "", "   ", "hello", "https://", "javascript:fetch('https://a.example')", "FILE:///etc/hosts",
            "data:text/html,https://a.example", "content://x/https://a.example", "mailto:a@b.example").forEach {
            assertEquals(it, SharedText.None, SharedText.parse(it))
        }
    }

    @Test
    fun hugeTextIsCutBetweenLinks() {
        val first = "https://a.example/kept "
        val text = first + "x".repeat(SharedText.MAX_CHARS - first.length - 10) + " https://a.example/cut-in-half"
        assertEquals(one("https://a.example/kept"), SharedText.parse(text))
    }
}
