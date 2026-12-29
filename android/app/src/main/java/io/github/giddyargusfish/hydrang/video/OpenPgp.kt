package io.github.giddyargusfish.hydrang.video

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/**
 * Just enough OpenPGP (RFC 4880 / 9580, v4 packets, RSA) to check a detached
 * signature against a bundled public key. HydraNG uses it to verify yt-dlp's
 * signed SHA2-256SUMS before trusting a self-update. Written for HydraNG.
 */
object OpenPgp {

    class Key(val fingerprint: String, val keyId: String, val n: BigInteger, val e: BigInteger)

    private class Packet(val tag: Int, val body: ByteArray)

    /** Strips ASCII armour if present. */
    fun dearmor(data: ByteArray): ByteArray {
        val text = runCatching { data.decodeToString() }.getOrNull() ?: return data
        if (!text.contains("-----BEGIN PGP")) return data
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("-----BEGIN PGP") }
        val end = lines.indexOfFirst { it.startsWith("-----END PGP") }
        var i = start + 1
        // Armour headers end at the first blank line.
        while (i < end && lines[i].isNotBlank()) {
            if (!lines[i].contains(':')) break
            i++
        }
        val b64 = lines.subList(i, end).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("=") }.joinToString("")
        return Base64.getDecoder().decode(b64)
    }

    private fun packets(data: ByteArray): List<Packet> {
        val out = ArrayList<Packet>()
        var p = 0
        while (p < data.size) {
            val h = data[p].toInt() and 0xFF
            require(h and 0x80 != 0) { "Not an OpenPGP packet" }
            p++
            val tag: Int
            val len: Int
            if (h and 0x40 != 0) {
                tag = h and 0x3F
                val b0 = data[p].toInt() and 0xFF
                when {
                    b0 < 192 -> { len = b0; p += 1 }
                    b0 < 224 -> { len = ((b0 - 192) shl 8) + (data[p + 1].toInt() and 0xFF) + 192; p += 2 }
                    b0 == 255 -> { len = u32(data, p + 1).toInt(); p += 5 }
                    else -> error("Partial-length packets are not supported")
                }
            } else {
                tag = (h shr 2) and 0x0F
                when (h and 3) {
                    0 -> { len = data[p].toInt() and 0xFF; p += 1 }
                    1 -> { len = u16(data, p); p += 2 }
                    2 -> { len = u32(data, p).toInt(); p += 4 }
                    else -> { len = data.size - p }
                }
            }
            require(len >= 0 && p + len <= data.size) { "Truncated OpenPGP packet" }
            out += Packet(tag, data.copyOfRange(p, p + len))
            p += len
        }
        return out
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 0xFF) shl 24) or ((b[at + 1].toLong() and 0xFF) shl 16) or ((b[at + 2].toLong() and 0xFF) shl 8) or (b[at + 3].toLong() and 0xFF)

    private fun mpi(b: ByteArray, at: Int): Pair<BigInteger, Int> {
        val bits = u16(b, at)
        val n = (bits + 7) / 8
        return BigInteger(1, b.copyOfRange(at + 2, at + 2 + n)) to at + 2 + n
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

    /** Every RSA primary key and subkey in a key file. */
    fun readKeys(data: ByteArray): List<Key> = packets(dearmor(data)).filter { it.tag == 6 || it.tag == 14 }.mapNotNull { pk ->
        val b = pk.body
        if (b[0].toInt() != 4) return@mapNotNull null
        val algo = b[5].toInt() and 0xFF
        if (algo != 1 && algo != 2 && algo != 3) return@mapNotNull null
        val (n, next) = mpi(b, 6)
        val (e, _) = mpi(b, next)
        val md = MessageDigest.getInstance("SHA-1")
        md.update(0x99.toByte())
        md.update((b.size shr 8).toByte())
        md.update(b.size.toByte())
        md.update(b)
        val fp = hex(md.digest())
        Key(fp, fp.takeLast(16), n, e)
    }

    /**
     * True when [signature] (detached, armoured or binary) is a valid v4 RSA
     * signature over [data] by one of [keys].
     */
    fun verify(data: ByteArray, signature: ByteArray, keys: List<Key>): Boolean {
        val sig = packets(dearmor(signature)).firstOrNull { it.tag == 2 } ?: return false
        val b = sig.body
        if (b[0].toInt() != 4) return false
        val sigType = b[1].toInt() and 0xFF
        val pubAlgo = b[2].toInt() and 0xFF
        val hashAlgo = b[3].toInt() and 0xFF
        if (pubAlgo != 1 && pubAlgo != 3) return false
        val hashedLen = u16(b, 4)
        val hashedEnd = 6 + hashedLen
        val unhashedLen = u16(b, hashedEnd)
        val issuers = HashSet<String>()
        subpackets(b, 6, hashedEnd, issuers)
        subpackets(b, hashedEnd + 2, hashedEnd + 2 + unhashedLen, issuers)
        var p = hashedEnd + 2 + unhashedLen
        p += 2 // left 16 bits of the hash
        val (s, _) = mpi(b, p)
        val javaAlgo = when (hashAlgo) {
            2 -> "SHA1withRSA"
            8 -> "SHA256withRSA"
            9 -> "SHA384withRSA"
            10 -> "SHA512withRSA"
            11 -> "SHA224withRSA"
            else -> return false
        }
        val signed = when (sigType) {
            0x00 -> data
            0x01 -> canonicalText(data)
            else -> return false
        }
        val trailer = ByteArrayOutputStream().apply {
            write(b, 0, hashedEnd)
            write(0x04); write(0xFF)
            write((hashedEnd ushr 24) and 0xFF); write((hashedEnd ushr 16) and 0xFF); write((hashedEnd ushr 8) and 0xFF); write(hashedEnd and 0xFF)
        }.toByteArray()
        val candidates = keys.filter { k -> issuers.isEmpty() || issuers.any { it == k.keyId || it == k.fingerprint } }
        for (k in candidates) {
            val pub = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(k.n, k.e))
            val modLen = (k.n.bitLength() + 7) / 8
            val raw = s.toByteArray().let { if (it.size > modLen) it.copyOfRange(it.size - modLen, it.size) else it }
            val padded = ByteArray(modLen - raw.size) + raw
            val v = Signature.getInstance(javaAlgo)
            v.initVerify(pub)
            v.update(signed)
            v.update(trailer)
            if (runCatching { v.verify(padded) }.getOrDefault(false)) return true
        }
        return false
    }

    private fun subpackets(b: ByteArray, from: Int, to: Int, issuers: MutableSet<String>) {
        var p = from
        while (p < to) {
            val b0 = b[p].toInt() and 0xFF
            val len: Int
            when {
                b0 < 192 -> { len = b0; p += 1 }
                b0 < 255 -> { len = ((b0 - 192) shl 8) + (b[p + 1].toInt() and 0xFF) + 192; p += 2 }
                else -> { len = u32(b, p + 1).toInt(); p += 5 }
            }
            if (len <= 0 || p + len > to) return
            val type = b[p].toInt() and 0x7F
            when (type) {
                16 -> issuers += hex(b.copyOfRange(p + 1, p + len))
                33 -> issuers += hex(b.copyOfRange(p + 2, p + len))
            }
            p += len
        }
    }

    private fun canonicalText(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            val c = data[i]
            if (c == '\n'.code.toByte() && (i == 0 || data[i - 1] != '\r'.code.toByte())) out.write('\r'.code)
            out.write(c.toInt())
            i++
        }
        return out.toByteArray()
    }
}
