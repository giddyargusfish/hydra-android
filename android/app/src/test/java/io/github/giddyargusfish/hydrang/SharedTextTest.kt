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

    @Test
    fun sentencePunctuationIsNotPartOfTheLink() {
        listOf("See https://a.example/f.zip!", "https://a.example/f.zip?", "[https://a.example/f.zip]",
            "{https://a.example/f.zip}", "(https://a.example/f.zip).", "https://a.example/f.zip\u3002",
            "https://a.example/f.zip\u200B", "\uFEFFhttps://a.example/f.zip").forEach {
            assertEquals(it, one("https://a.example/f.zip"), SharedText.parse(it))
        }
        assertEquals(one("https://a.example/Foo_(bar)"), SharedText.parse("(https://a.example/Foo_(bar))"))
        assertEquals(one("http://[::1]"), SharedText.parse("http://[::1]"))
    }

    @Test
    fun joinedLinksAreSeparated() {
        val both = SharedText.Many("https://a.example/1\nhttps://a.example/2")
        listOf(",", ";", "\u00A0", "\u200B").forEach {
            assertEquals(it, both, SharedText.parse("https://a.example/1${it}https://a.example/2"))
        }
    }

    @Test
    fun magnetAfterAnEqualsSignOrSlashIsStillFound() {
        val link = "magnet:?xt=urn:btih:abc"
        listOf("url=$link&tr=http://t.example/a" to "$link&tr=http://t.example/a", "x=$link" to link,
            "<a href=$link>" to link).forEach { (text, expected) -> assertEquals(text, one(expected), SharedText.parse(text)) }
        val page = "https://a.example/?$link"
        assertEquals(one(page), SharedText.parse(page))
    }

    @Test(timeout = 2_000)
    fun aLongRunOfClosersIsCheap() {
        assertEquals(one("https://a.example/"), SharedText.parse("https://a.example/" + ")".repeat(99_000)))
    }

    @Test
    fun otherSchemesAndEmptyHostsAreNotDownloads() {
        listOf("sftp://a.example/f.iso", "xftp://a.example/f", "https:///", "\u200Bjavascript:x('https://a.example')")
            .forEach { assertEquals(it, SharedText.None, SharedText.parse(it)) }
    }

    @Test
    fun magnetsAreTidiedAndKeptWhole() {
        val link = "magnet:?xt=urn:btih:abc123"
        assertEquals(one(link), SharedText.parse("Get $link."))
        assertEquals(one(link), SharedText.parse("<a href=\"$link\">"))
        assertEquals(one(link), SharedText.parse("$link from https://a.example/page"))
        val named = "$link&dn=\"name\"&tr=http://t.example/a"
        assertEquals(one(named), SharedText.parse(named))
        val inQuery = "https://a.example/go?u=magnet:?xt=urn:btih:abc123"
        assertEquals(one(inQuery), SharedText.parse(inQuery))
    }
}

