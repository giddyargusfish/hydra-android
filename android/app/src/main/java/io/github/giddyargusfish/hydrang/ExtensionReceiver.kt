package io.github.giddyargusfish.hydrang

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.giddyargusfish.hydrang.video.VideoRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Receives links from the Hydra browser extension (Firefox for Android and
 * other browsers that run extensions) over a WebSocket on 127.0.0.1:6799,
 * falling back to 16799 — the ports and JSON messages the extension speaks,
 * as documented in extensions/chrome/README.md. Written for HydraNG from that
 * description; no desktop code is used.
 *
 * Android has no native-messaging host to hand the extension a token, so
 * instead every link waits for the user to approve or decline it in a
 * notification. Only connections whose Origin is a browser extension are
 * accepted, and only on the loopback interface. Off by default
 * (Options > General > Browser extension).
 */
object ExtensionReceiver {
    private val PORTS = intArrayOf(6799, 16799)
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private const val MAX_FRAME = 1 shl 20
    private const val CHANNEL = "extension"
    const val ACTION_APPROVE = "io.github.giddyargusfish.hydrang.EXT_APPROVE"
    const val ACTION_DECLINE = "io.github.giddyargusfish.hydrang.EXT_DECLINE"
    const val EXTRA_REQUEST = "request"

    private data class Pending(val urls: List<String>, val fileName: String, val referer: String, val cookie: String, val userAgent: String)

    private val pending = ConcurrentHashMap<Int, Pending>()
    private val nextId = AtomicInteger(1)
    @Volatile private var server: ServerSocket? = null
    @Volatile var port: Int = 0
        private set

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        val app = context.applicationContext
        for (p in PORTS) {
            val s = runCatching { ServerSocket(p, 8, InetAddress.getByName("127.0.0.1")) }.getOrNull() ?: continue
            server = s
            port = p
            AppLog.i("extension receiver listening on 127.0.0.1:$p")
            Thread({ acceptLoop(app, s) }, "hydrang-ext").apply { isDaemon = true }.start()
            return
        }
        AppLog.w("extension receiver: ports ${PORTS.joinToString()} are busy")
    }

    @Synchronized
    fun stop() {
        server?.let { runCatching { it.close() } }
        server = null
        port = 0
    }

    private fun acceptLoop(context: Context, s: ServerSocket) {
        while (!s.isClosed) {
            val c = runCatching { s.accept() }.getOrNull() ?: break
            Thread({ runCatching { serve(context, c) }; runCatching { c.close() } }, "hydrang-ext-conn").apply { isDaemon = true }.start()
        }
    }

    private fun isExtensionOrigin(origin: String): Boolean {
        val o = origin.lowercase()
        return o.startsWith("chrome-extension://") || o.startsWith("moz-extension://") ||
            o.startsWith("safari-web-extension://") || o.startsWith("extension://")
    }

    private fun serve(context: Context, c: Socket) {
        c.soTimeout = 0
        val input = BufferedInputStream(c.getInputStream())
        val out = c.getOutputStream()
        val headers = readHeaders(input) ?: return
        val key = headers["sec-websocket-key"]
        val origin = headers["origin"] ?: ""
        if (key == null || headers["upgrade"]?.lowercase() != "websocket" || !isExtensionOrigin(origin)) {
            out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val accept = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray()), android.util.Base64.NO_WRAP)
        out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
        out.flush()
        while (true) {
            val (opcode, payload) = readFrame(input) ?: return
            when (opcode) {
                0x1 -> {
                    val reply = runCatching { handle(context, JSONObject(payload.decodeToString())) }
                        .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "bad request") }
                    sendText(out, reply.toString())
                }
                0x8 -> { sendFrame(out, 0x8, ByteArray(0)); return }
                0x9 -> sendFrame(out, 0xA, payload)
                else -> Unit
            }
        }
    }

    private fun readHeaders(input: InputStream): Map<String, String>? {
        val sb = StringBuilder()
        while (sb.length < 16_384) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        val lines = sb.split("\r\n")
        if (lines.firstOrNull()?.startsWith("GET ") != true) return null
        return lines.drop(1).mapNotNull { l ->
            val i = l.indexOf(':')
            if (i <= 0) null else l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
        }.toMap()
    }

    private fun readFully(input: InputStream, n: Int): ByteArray? {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    /** One frame; continuation frames are joined. Client frames must be masked. */
    private fun readFrame(input: InputStream): Pair<Int, ByteArray>? {
        var opcode = -1
        val data = java.io.ByteArrayOutputStream()
        while (true) {
            val h = readFully(input, 2) ?: return null
            val fin = (h[0].toInt() and 0x80) != 0
            val op = h[0].toInt() and 0x0F
            val masked = (h[1].toInt() and 0x80) != 0
            var len = (h[1].toInt() and 0x7F).toLong()
            if (len == 126L) {
                val e = readFully(input, 2) ?: return null
                len = ((e[0].toInt() and 0xFF) shl 8 or (e[1].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                val e = readFully(input, 8) ?: return null
                len = e.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
            }
            if (!masked || len > MAX_FRAME || data.size() + len > MAX_FRAME) return null
            val mask = readFully(input, 4) ?: return null
            val p = readFully(input, len.toInt()) ?: return null
            for (i in p.indices) p[i] = (p[i].toInt() xor mask[i % 4].toInt()).toByte()
            if (op >= 0x8) return op to p // control frames are never fragmented
            if (opcode < 0) opcode = op
            data.write(p)
            if (fin) return opcode to data.toByteArray()
        }
    }

    private fun sendText(out: OutputStream, text: String) = sendFrame(out, 0x1, text.toByteArray())

    @Synchronized
    private fun sendFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val header = java.io.ByteArrayOutputStream()
        header.write(0x80 or opcode)
        when {
            payload.size < 126 -> header.write(payload.size)
            payload.size < 65536 -> { header.write(126); header.write(payload.size shr 8); header.write(payload.size and 0xFF) }
            else -> { header.write(127); for (i in 7 downTo 0) header.write(((payload.size.toLong() shr (8 * i)) and 0xFF).toInt()) }
        }
        out.write(header.toByteArray())
        out.write(payload)
        out.flush()
    }

    private fun baseReply(o: JSONObject): JSONObject = JSONObject().put("ok", true).put("capture", true)
        .put("auto_types", JSONArray()).put("dont_start_sites", JSONArray()).put("version", "HydraNG " + BuildConfig.VERSION_NAME)
        .also { r -> if (o.has("id")) r.put("id", o.get("id")) }

    private fun handle(context: Context, o: JSONObject): JSONObject {
        val reply = baseReply(o)
        when (o.optString("type")) {
            "auth", "ping", "config", "open" -> Unit
            "download" -> {
                val url = o.optString("url").trim()
                require(url.isNotEmpty()) { "missing url" }
                ask(context, Pending(listOf(url), o.optString("filename"), o.optString("referer"), o.optString("cookies"), o.optString("user_agent")))
                reply.put("pending", true)
            }
            "links" -> {
                val a = o.optJSONArray("urls") ?: JSONArray()
                val urls = (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() }.distinct().take(500)
                require(urls.isNotEmpty()) { "no links" }
                ask(context, Pending(urls, "", "", "", ""))
                reply.put("pending", true)
            }
            else -> return reply.put("ok", false).put("error", "unknown request")
        }
        return reply
    }

    private fun ask(context: Context, p: Pending) {
        val id = nextId.getAndIncrement()
        pending[id] = p
        val nm = NotificationManagerCompat.from(context)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(
                android.app.NotificationChannel(CHANNEL, context.tr("Links from the browser extension"), android.app.NotificationManager.IMPORTANCE_HIGH),
            )
        }
        fun action(a: String) = PendingIntent.getBroadcast(
            context, id * 2 + if (a == ACTION_APPROVE) 0 else 1,
            Intent(context, ActionReceiver::class.java).setAction(a).putExtra(EXTRA_REQUEST, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (p.urls.size == 1) context.tr("Download this link?") else context.tr("Download these links?") + " (${p.urls.size})"
        val text = p.fileName.ifBlank { p.urls.first() }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_hydra)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(p.urls.take(5).joinToString("\n")))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(0, context.tr("Download"), action(ACTION_APPROVE))
            .addAction(0, context.tr("Decline"), action(ACTION_DECLINE))
            .setDeleteIntent(action(ACTION_DECLINE))
            .build()
        if (!nm.areNotificationsEnabled()) {
            AppLog.w("extension link ignored: notifications are off, so it can't be approved")
            pending.remove(id)
            return
        }
        try { nm.notify(NOTIFY_BASE + id % 1000, n) } catch (_: SecurityException) { pending.remove(id) }
    }

    private const val NOTIFY_BASE = 5000

    /** Called from the notification's Download / Decline buttons. */
    fun answer(context: Context, id: Int, approve: Boolean) {
        NotificationManagerCompat.from(context).cancel(NOTIFY_BASE + id % 1000)
        val p = pending.remove(id) ?: return
        if (!approve) {
            AppLog.i("declined ${p.urls.size} link(s) from the browser extension")
            return
        }
        val m = DownloadManager.get(context)
        val s = m.settings.value
        Thread {
            for (url in p.urls) {
                val r = when (m.detectType(url)) {
                    LinkType.TORRENT -> m.addTorrentLink(url, true, null, null)
                    LinkType.VIDEO -> m.addVideo(VideoRequest.fromSettings(url, s).copy(referer = p.referer, cookie = p.cookie, userAgent = p.userAgent))
                    else -> m.add(
                        AddRequest(
                            urls = listOf(url), fileName = p.fileName.ifBlank { null }?.takeIf { p.urls.size == 1 },
                            referer = p.referer, cookie = p.cookie, duplicate = DuplicateAction.RENAME,
                        ),
                    )
                }
                if (r is AddResult.Failed) m.reportError(r.message)
            }
            AppLog.i("added ${p.urls.size} link(s) from the browser extension")
        }.start()
    }
}
