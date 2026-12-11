package com.example

import android.os.SystemClock
import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Server HTTP/1.1 + WebSocket RFC 6455 thuần Java Socket, không dùng thư viện ngoài
class HttpWsServer(
    private val viewerHtmlProvider: () -> ByteArray,
    private val configProvider: () -> ServerConfig,
    private val stateProvider: () -> StreamState,
    private val onViewersChanged: (List<ViewerInfo>) -> Unit,
    private val onViewerNeedsKeyframe: () -> Unit,
    private val onLog: (String) -> Unit
) {
    data class ServerConfig(
        val port: Int,
        val pin: String,
        val maxViewers: Int,
        val title: String
    )

    private data class OutFrame(
        val opcode: Int,
        val payload: ByteArray,
        val isMedia: Boolean = false
    )

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    private val seqGen = AtomicInteger(1)
    private val viewers = ConcurrentHashMap<String, ViewerConn>()

    @Volatile private var currentMime: String? = null
    @Volatile private var currentInitSegment: ByteArray? = null
    @Volatile private var currentStartTimeMs: Long = 0L

    val viewerCount: Int
        get() = viewers.size

    fun start(port: Int): Result<Unit> {
        stop()
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            serverSocket = ss
            running.set(true)
            acceptThread = Thread({ acceptLoop(ss) }, "ipcam-http-accept").apply {
                isDaemon = true
                start()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        for (v in viewers.values) {
            v.closeNow()
        }
        viewers.clear()
        notifyViewersChanged()
    }

    fun getViewerList(): List<ViewerInfo> =
        viewers.values
            .sortedBy { it.order }
            .map { ViewerInfo(it.id, it.ip, it.statusText()) }

    fun kick(targetId: String): Int {
        val targets = if (targetId == "all") viewers.values.toList() else listOfNotNull(viewers[targetId])
        var count = 0
        for (v in targets) {
            v.enqueueControlText("""{"type":"kicked"}""")
            v.closeAfterFlush()
            count++
        }
        return count
    }

    fun broadcastState(state: StreamState) {
        val json = stateToJson("state", state)
        for (v in viewers.values) {
            v.enqueueControlText(json)
        }
        if (!state.live) {
            currentMime = null
            currentInitSegment = null
        }
    }

    // Gọi khi encoder có SPS/PPS mới (bắt đầu phát, đổi độ phân giải, đổi camera)
    fun onInitSegment(mime: String, initSegment: ByteArray, startTimeMs: Long) {
        val hadPrev = currentInitSegment != null
        currentMime = mime
        currentInitSegment = initSegment
        currentStartTimeMs = startTimeMs

        val initJson = """{"type":"init","mime":"${NetworkUtils.jsonEscape(mime)}","startTime":$startTimeMs}"""
        for (v in viewers.values) {
            v.resetForNewStream(hadPrev, initJson, initSegment)
        }
    }

    // Đẩy phân đoạn video tới tất cả người xem — TUYỆT ĐỐI không chặn luồng encoder
    fun broadcastVideo(fragment: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        if (viewers.isEmpty()) return
        for (v in viewers.values) {
            v.offerVideo(fragment, ptsUs, isKeyFrame)
        }
    }

    // Đẩy phân đoạn audio tới tất cả người xem đã đồng bộ keyframe
    fun broadcastAudio(fragment: ByteArray, ptsUs: Long) {
        if (viewers.isEmpty()) return
        for (v in viewers.values) {
            v.offerAudio(fragment, ptsUs)
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val sock = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            Thread({ handleClient(sock) }, "ipcam-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(sock: Socket) {
        var keepOpen = false
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 15_000
            val inp = BufferedInputStream(sock.getInputStream(), 8192)
            val out = sock.getOutputStream()

            val headerText = readHttpHeaders(inp) ?: return
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return
            val reqParts = lines[0].split(" ")
            if (reqParts.size < 2) return
            val method = reqParts[0].uppercase()
            val target = reqParts[1]

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase()] =
                        lines[i].substring(idx + 1).trim()
                }
            }

            val qIdx = target.indexOf('?')
            val path = if (qIdx >= 0) target.substring(0, qIdx) else target
            val query = if (qIdx >= 0) target.substring(qIdx + 1) else ""

            val upgrade = headers["upgrade"]?.lowercase()
            if (upgrade == "websocket" && path == "/ws") {
                val wsKey = headers["sec-websocket-key"]
                if (wsKey.isNullOrBlank()) {
                    writeHttp(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad request".toByteArray(), false)
                    return
                }
                val acceptKey = computeWsAccept(wsKey)
                val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $acceptKey\r\n\r\n"
                out.write(handshake.toByteArray(Charsets.ISO_8859_1))
                out.flush()

                val pin = parseQueryParam(query, "pin")
                val peerIp = sock.inetAddress?.hostAddress ?: "?"
                keepOpen = true
                handleViewerWebSocket(sock, inp, out, pin, peerIp)
                return
            }

            val headOnly = method == "HEAD"
            if (method != "GET" && !headOnly) {
                writeHttp(out, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Method not allowed".toByteArray(), false)
                return
            }

            when (path) {
                "/" -> {
                    val html = viewerHtmlProvider()
                    writeHttp(out, 200, "OK", "text/html; charset=utf-8", html, headOnly)
                }
                "/config" -> {
                    val cfg = configProvider()
                    val body = """{"title":"${NetworkUtils.jsonEscape(cfg.title)}","pin":${cfg.pin.isNotEmpty()}}"""
                    writeHttp(out, 200, "OK", "application/json; charset=utf-8", body.toByteArray(Charsets.UTF_8), headOnly)
                }
                "/favicon.ico" -> {
                    writeHttp(out, 404, "Not Found", "text/plain; charset=utf-8", ByteArray(0), headOnly)
                }
                else -> {
                    writeHttp(out, 404, "Not Found", "text/plain; charset=utf-8", "Không tìm thấy trang".toByteArray(Charsets.UTF_8), headOnly)
                }
            }
        } catch (_: Exception) {
            // Không để lỗi từ 1 kết nối ảnh hưởng server
        } finally {
            if (!keepOpen) {
                try { sock.close() } catch (_: Exception) {}
            }
        }
    }

    private fun handleViewerWebSocket(
        sock: Socket,
        inp: InputStream,
        out: OutputStream,
        pin: String,
        peerIp: String
    ) {
        val cfg = configProvider()
        if (cfg.pin.isNotEmpty() && !NetworkUtils.constantTimeEquals(pin, cfg.pin)) {
            sendImmediateTextAndClose(sock, out, """{"type":"denied","reason":"pin"}""")
            return
        }
        if (viewers.size >= cfg.maxViewers) {
            sendImmediateTextAndClose(sock, out, """{"type":"denied","reason":"full"}""")
            return
        }

        val order = seqGen.getAndIncrement()
        val id = "v$order"
        val conn = ViewerConn(id, order, peerIp, sock, out)
        viewers[id] = conn
        onLog("$id ($peerIp) vào xem — hiện có ${viewers.size} người")
        notifyViewersChanged()

        val state = stateProvider()
        val helloJson = """{"type":"hello","id":"$id","state":${stateBodyJson(state)}}"""
        conn.enqueueControlText(helloJson)

        val mime = currentMime
        val initSeg = currentInitSegment
        if (state.live && mime != null && initSeg != null) {
            val initJson = """{"type":"init","mime":"${NetworkUtils.jsonEscape(mime)}","startTime":$currentStartTimeMs}"""
            conn.resetForNewStream(false, initJson, initSeg)
            onViewerNeedsKeyframe()
        }

        conn.startWriter()
        try {
            // Ping mỗi 20s bằng socket timeout; đóng sau 75s không phản hồi
            sock.soTimeout = 20_000
            var lastRx = SystemClock.elapsedRealtime()
            while (running.get() && !conn.isClosed()) {
                val frame = try {
                    readWsFrame(inp)
                } catch (_: SocketTimeoutException) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastRx > 75_000L) {
                        break
                    }
                    conn.enqueuePing()
                    continue
                } ?: break

                lastRx = SystemClock.elapsedRealtime()
                when (frame.opcode) {
                    0x8 -> { // Close
                        conn.enqueueCloseReply(frame.payload)
                        break
                    }
                    0x9 -> { // Ping -> Pong
                        conn.enqueuePong(frame.payload)
                    }
                    0xA -> { // Pong
                        // Đã cập nhật lastRx
                    }
                    else -> {
                        // Người xem MSE không cần gửi dữ liệu điều khiển lên server
                    }
                }
            }
        } catch (_: Exception) {
            // Ngắt kết nối bình thường
        } finally {
            conn.closeNow()
            if (viewers.remove(id, conn)) {
                onLog("$id đã rời — còn ${viewers.size} người")
                notifyViewersChanged()
            }
        }
    }

    private fun notifyViewersChanged() {
        onViewersChanged(getViewerList())
    }

    private fun sendImmediateTextAndClose(sock: Socket, out: OutputStream, json: String) {
        try {
            writeWsFrame(out, 0x1, json.toByteArray(Charsets.UTF_8))
            writeWsFrame(out, 0x8, byteArrayOf(0x03, 0xE8.toByte()))
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun stateToJson(type: String, s: StreamState): String =
        """{"type":"$type","live":${s.live},"mic":${s.mic},"rot":${s.rot},"ratio":"${NetworkUtils.jsonEscape(s.ratio)}","mirror":${s.mirror},"w":${s.w},"h":${s.h}}"""

    private fun stateBodyJson(s: StreamState): String =
        """{"live":${s.live},"mic":${s.mic},"rot":${s.rot},"ratio":"${NetworkUtils.jsonEscape(s.ratio)}","mirror":${s.mirror},"w":${s.w},"h":${s.h}}"""

    // Hàng đợi gửi có giới hạn (~2 giây) cho từng người xem để không chặn encoder
    private inner class ViewerConn(
        val id: String,
        val order: Int,
        val ip: String,
        private val sock: Socket,
        private val out: OutputStream
    ) {
        private val lock = Object()
        private val queue = ArrayDeque<OutFrame>()
        private var queuedMediaBytes = 0
        private var queuedMediaFrames = 0
        private var closed = false
        private var closeWhenEmpty = false

        @Volatile private var hasInit = false
        @Volatile private var waitingKeyframe = true
        @Volatile private var syncedPtsUs = Long.MAX_VALUE
        @Volatile private var everSentFrame = false

        fun isClosed(): Boolean = closed

        fun statusText(): String = when {
            !stateProvider().live -> "chờ phát"
            everSentFrame && !waitingKeyframe -> "đang xem"
            else -> "đang nối"
        }

        fun startWriter() {
            Thread({ writeLoop() }, "ipcam-ws-w-$id").apply {
                isDaemon = true
                start()
            }
        }

        fun enqueueControlText(json: String) {
            synchronized(lock) {
                if (closed) return
                queue.addLast(OutFrame(0x1, json.toByteArray(Charsets.UTF_8), false))
                lock.notifyAll()
            }
        }

        fun enqueuePing() {
            synchronized(lock) {
                if (closed) return
                queue.addLast(OutFrame(0x9, ByteArray(0), false))
                lock.notifyAll()
            }
        }

        fun enqueuePong(data: ByteArray) {
            synchronized(lock) {
                if (closed) return
                queue.addLast(OutFrame(0xA, data, false))
                lock.notifyAll()
            }
        }

        fun enqueueCloseReply(data: ByteArray) {
            synchronized(lock) {
                if (closed) return
                val code = if (data.size >= 2) data.copyOfRange(0, 2) else ByteArray(0)
                queue.addLast(OutFrame(0x8, code, false))
                closeWhenEmpty = true
                lock.notifyAll()
            }
        }

        fun resetForNewStream(sendResetFirst: Boolean, initJson: String, initSegment: ByteArray) {
            synchronized(lock) {
                if (closed) return
                clearMediaLocked()
                if (sendResetFirst && hasInit) {
                    queue.addLast(OutFrame(0x1, """{"type":"reset"}""".toByteArray(Charsets.UTF_8), false))
                }
                queue.addLast(OutFrame(0x1, initJson.toByteArray(Charsets.UTF_8), false))
                queue.addLast(OutFrame(0x2, initSegment, false))
                hasInit = true
                waitingKeyframe = true
                syncedPtsUs = Long.MAX_VALUE
                lock.notifyAll()
            }
        }

        fun offerVideo(fragment: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
            var becameActive = false
            synchronized(lock) {
                if (closed || !hasInit) return
                if (waitingKeyframe) {
                    if (!isKeyFrame) return
                    waitingKeyframe = false
                    syncedPtsUs = ptsUs
                    if (!everSentFrame) {
                        everSentFrame = true
                        becameActive = true
                    }
                }
                if (queuedMediaBytes + fragment.size > MAX_QUEUE_BYTES || queuedMediaFrames >= MAX_QUEUE_FRAMES) {
                    clearMediaLocked()
                    if (!isKeyFrame) {
                        // Người xem chậm -> bỏ gói cũ và chờ keyframe kế tiếp
                        waitingKeyframe = true
                        return
                    }
                    syncedPtsUs = ptsUs
                }
                queue.addLast(OutFrame(0x2, fragment, true))
                queuedMediaBytes += fragment.size
                queuedMediaFrames++
                lock.notifyAll()
            }
            if (becameActive) notifyViewersChanged()
        }

        fun offerAudio(fragment: ByteArray, ptsUs: Long) {
            synchronized(lock) {
                if (closed || !hasInit || waitingKeyframe || ptsUs < syncedPtsUs) return
                if (queuedMediaBytes + fragment.size > MAX_QUEUE_BYTES || queuedMediaFrames >= MAX_QUEUE_FRAMES) {
                    return
                }
                queue.addLast(OutFrame(0x2, fragment, true))
                queuedMediaBytes += fragment.size
                queuedMediaFrames++
                lock.notifyAll()
            }
        }

        private fun clearMediaLocked() {
            val it = queue.iterator()
            while (it.hasNext()) {
                if (it.next().isMedia) it.remove()
            }
            queuedMediaBytes = 0
            queuedMediaFrames = 0
        }

        fun closeAfterFlush() {
            synchronized(lock) {
                closeWhenEmpty = true
                queue.addLast(OutFrame(0x8, byteArrayOf(0x03, 0xE8.toByte()), false))
                lock.notifyAll()
            }
        }

        fun closeNow() {
            synchronized(lock) {
                closed = true
                queue.clear()
                queuedMediaBytes = 0
                queuedMediaFrames = 0
                lock.notifyAll()
            }
            try { sock.close() } catch (_: Exception) {}
        }

        private fun writeLoop() {
            try {
                while (true) {
                    val frame: OutFrame? = synchronized(lock) {
                        while (queue.isEmpty() && !closed && !closeWhenEmpty) {
                            lock.wait()
                        }
                        if (closed) null
                        else if (queue.isEmpty() && closeWhenEmpty) null
                        else {
                            val f = queue.removeFirst()
                            if (f.isMedia) {
                                queuedMediaBytes = (queuedMediaBytes - f.payload.size).coerceAtLeast(0)
                                queuedMediaFrames = (queuedMediaFrames - 1).coerceAtLeast(0)
                            }
                            f
                        }
                    }
                    if (frame == null) break
                    writeWsFrame(out, frame.opcode, frame.payload)
                    out.flush()
                    if (frame.opcode == 0x8) break
                }
            } catch (_: Exception) {
                // Socket bị đóng
            } finally {
                closeNow()
            }
        }
    }

    private data class InFrame(val opcode: Int, val payload: ByteArray)

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_WS_IN_BYTES = 64 * 1024
        // Giới hạn ~2 giây dữ liệu cho mỗi người xem
        private const val MAX_QUEUE_BYTES = 1_500_000
        private const val MAX_QUEUE_FRAMES = 120

        private fun computeWsAccept(key: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(Charsets.ISO_8859_1))
            return Base64.encodeToString(sha1, Base64.NO_WRAP)
        }

        private fun readHttpHeaders(inp: InputStream): String? {
            val buf = ByteArrayOutputStream(512)
            var state = 0
            while (buf.size() < MAX_HEADER_BYTES) {
                val b = inp.read()
                if (b < 0) return null
                buf.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (state == 4) {
                    return buf.toString(Charsets.ISO_8859_1.name())
                }
            }
            return null
        }

        private fun parseQueryParam(query: String, key: String): String {
            if (query.isEmpty()) return ""
            for (pair in query.split('&')) {
                val idx = pair.indexOf('=')
                val k = if (idx >= 0) pair.substring(0, idx) else pair
                if (k == key) {
                    val v = if (idx >= 0) pair.substring(idx + 1) else ""
                    return try { URLDecoder.decode(v, "UTF-8") } catch (_: Exception) { v }
                }
            }
            return ""
        }

        private fun writeHttp(
            out: OutputStream,
            status: Int,
            reason: String,
            contentType: String,
            body: ByteArray,
            headOnly: Boolean
        ) {
            val head = "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "X-Content-Type-Options: nosniff\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            if (!headOnly && body.isNotEmpty()) {
                out.write(body)
            }
            out.flush()
        }

        private fun writeWsFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
            val len = payload.size
            val head = when {
                len < 126 -> byteArrayOf((0x80 or opcode).toByte(), len.toByte())
                len < 65536 -> byteArrayOf(
                    (0x80 or opcode).toByte(),
                    126.toByte(),
                    ((len ushr 8) and 0xFF).toByte(),
                    (len and 0xFF).toByte()
                )
                else -> byteArrayOf(
                    (0x80 or opcode).toByte(),
                    127.toByte(),
                    0, 0, 0, 0,
                    ((len ushr 24) and 0xFF).toByte(),
                    ((len ushr 16) and 0xFF).toByte(),
                    ((len ushr 8) and 0xFF).toByte(),
                    (len and 0xFF).toByte()
                )
            }
            out.write(head)
            if (len > 0) out.write(payload)
        }

        private fun readWsFrame(inp: InputStream): InFrame? {
            val b1 = inp.read()
            if (b1 < 0) return null
            val b2 = inp.read()
            if (b2 < 0) return null

            val opcode = b1 and 0x0F
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) {
                val h = readByteOrEof(inp)
                val l = readByteOrEof(inp)
                len = ((h shl 8) or l).toLong()
            } else if (len == 127L) {
                len = 0L
                for (i in 0 until 8) {
                    len = (len shl 8) or readByteOrEof(inp).toLong()
                }
            }
            if (len < 0 || len > MAX_WS_IN_BYTES) return null

            val mask = if (masked) ByteArray(4).also { readFully(inp, it) } else null
            val data = ByteArray(len.toInt())
            if (data.isNotEmpty()) {
                readFully(inp, data)
                if (mask != null) {
                    for (i in data.indices) {
                        data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }
            }
            return InFrame(opcode, data)
        }

        private fun readByteOrEof(inp: InputStream): Int {
            val v = inp.read()
            if (v < 0) throw EOFException()
            return v
        }

        private fun readFully(inp: InputStream, buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = inp.read(buf, off, buf.size - off)
                if (n < 0) throw EOFException()
                off += n
            }
        }
    }
}
