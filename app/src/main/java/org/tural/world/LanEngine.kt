package org.tural.world

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class LanPeer(
    val name: String,
    val os: String,
    val ip: String,
    val port: Int,
    val lastSeen: Long
)

class LanEngine(
    private val context: Context,
    private val deviceName: String = Build.MODEL ?: "Android-Phone",
    private val onPeersUpdated: (List<LanPeer>) -> Unit,
    private val onTextReceived: (sender: String, text: String) -> Unit,
    private val onFileReceived: (sender: String, fileName: String, shortSha: String) -> Unit,
    private val onProgress: (fileName: String, percent: Int) -> Unit,
    private val onLog: (String) -> Unit
) {
    companion object {
        const val DISCOVERY_PORT = 45454
        const val TRANSFER_PORT = 45455
        const val BUFFER_SIZE = 65536
        val MAGIC_HEADER = "WORLD_LAN_V1".toByteArray(Charsets.UTF_8)

        fun isPrivateLanIp(ip: String): Boolean {
            return try {
                val addr = InetAddress.getByName(ip)
                if (addr !is Inet4Address) return false
                if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) {
                    return false
                }
                addr.isSiteLocalAddress
            } catch (_: Exception) {
                false
            }
        }

        fun getLocalLanIp(): String {
            val candidates = mutableListOf<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (isPrivateLanIp(ip)) {
                                candidates.add(ip)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            candidates.sortBy { ip ->
                when {
                    ip.startsWith("192.168.") -> 0
                    ip.startsWith("10.") -> 1
                    else -> 2
                }
            }
            return candidates.firstOrNull() ?: "127.0.0.1"
        }

        fun getBroadcastAddress(localIp: String): String {
            if (!isPrivateLanIp(localIp)) return "255.255.255.255"
            val parts = localIp.split(".")
            return if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}.255" else "255.255.255.255"
        }
    }

    @Volatile
    private var running = false
    private val peers = ConcurrentHashMap<String, LanPeer>()
    private val executor = Executors.newCachedThreadPool()
    private var udpSocket: DatagramSocket? = null
    private var tcpServer: ServerSocket? = null

    var localIp: String = getLocalLanIp()
        private set

    fun start() {
        if (running) return
        running = true
        localIp = getLocalLanIp()
        executor.execute { udpListenerLoop() }
        executor.execute { udpBroadcasterLoop() }
        executor.execute { tcpServerLoop() }
        onLog("[NET] Узел запущен: $deviceName ($localIp) • Только LAN (RFC1918)")
    }

    fun stop() {
        running = false
        try { udpSocket?.close() } catch (_: Exception) {}
        try { tcpServer?.close() } catch (_: Exception) {}
    }

    fun scanNow() {
        executor.execute { sendBeacon() }
    }

    private fun sendBeacon() {
        localIp = getLocalLanIp()
        if (!isPrivateLanIp(localIp)) return
        try {
            val json = JSONObject().apply {
                put("magic", "WORLD_DISCOVERY")
                put("name", deviceName)
                put("os", "ANDROID")
                put("ip", localIp)
                put("port", TRANSFER_PORT)
            }
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            val bcast = InetAddress.getByName(getBroadcastAddress(localIp))
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 1000
                sock.send(DatagramPacket(bytes, bytes.size, bcast, DISCOVERY_PORT))
            }
        } catch (_: Exception) {
        }
    }

    private fun udpBroadcasterLoop() {
        while (running) {
            sendBeacon()
            val now = System.currentTimeMillis()
            var changed = false
            val it = peers.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (now - entry.value.lastSeen > 7500L) {
                    it.remove()
                    changed = true
                }
            }
            if (changed) {
                onPeersUpdated(peers.values.toList())
            }
            try {
                Thread.sleep(2000L)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun udpListenerLoop() {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", DISCOVERY_PORT))
                soTimeout = 1000
            }
            udpSocket = sock
            val buf = ByteArray(4096)
            while (running) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val senderIp = pkt.address?.hostAddress ?: continue
                    if (!isPrivateLanIp(senderIp) || senderIp == localIp) continue
                    val raw = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val msg = JSONObject(raw)
                    if (msg.optString("magic") != "WORLD_DISCOVERY") continue

                    val isNew = !peers.containsKey(senderIp)
                    val peer = LanPeer(
                        name = msg.optString("name", "PC"),
                        os = msg.optString("os", "WIN"),
                        ip = senderIp,
                        port = msg.optInt("port", TRANSFER_PORT),
                        lastSeen = System.currentTimeMillis()
                    )
                    peers[senderIp] = peer
                    if (isNew) {
                        onLog("[LAN] Обнаружено устройство: ${peer.name} ($senderIp)")
                    }
                    onPeersUpdated(peers.values.toList())
                } catch (_: java.net.SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            onLog("[ERR] Ошибка UDP порта $DISCOVERY_PORT: ${e.message}")
        }
    }

    private fun tcpServerLoop() {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", TRANSFER_PORT))
                soTimeout = 1000
            }
            tcpServer = srv
            while (running) {
                try {
                    val client = srv.accept()
                    val clientIp = client.inetAddress?.hostAddress ?: ""
                    if (!isPrivateLanIp(clientIp)) {
                        onLog("[BLOCK] Отклонено внешнее подключение: $clientIp")
                        client.close()
                        continue
                    }
                    executor.execute { handleIncomingClient(client, clientIp) }
                } catch (_: java.net.SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            onLog("[ERR] Ошибка TCP сервера $TRANSFER_PORT: ${e.message}")
        }
    }

    private fun handleIncomingClient(socket: Socket, clientIp: String) {
        socket.use { sock ->
            try {
                val input = DataInputStream(sock.getInputStream())
                val output = DataOutputStream(sock.getOutputStream())

                val magic = ByteArray(MAGIC_HEADER.size)
                input.readFully(magic)
                if (!magic.contentEquals(MAGIC_HEADER)) return

                val metaLen = input.readInt()
                if (metaLen <= 0 || metaLen > 1024 * 1024) return
                val metaBytes = ByteArray(metaLen)
                input.readFully(metaBytes)
                val meta = JSONObject(String(metaBytes, Charsets.UTF_8))

                val type = meta.optString("type")
                val sender = meta.optString("sender", clientIp)

                if (type == "TEXT") {
                    val size = meta.getInt("size")
                    val textBytes = ByteArray(size)
                    input.readFully(textBytes)
                    val text = String(textBytes, Charsets.UTF_8)
                    output.write("OK".toByteArray(Charsets.UTF_8))
                    output.flush()
                    onLog("[CLIPBOARD] Текст от $sender")
                    onTextReceived(sender, text)
                } else if (type == "FILE") {
                    val rawName = File(meta.getString("filename")).name
                    val totalSize = meta.getLong("size")
                    val expectedSha = meta.optString("sha256", "")

                    val digest = MessageDigest.getInstance("SHA-256")
                    var received = 0L
                    val buf = ByteArray(BUFFER_SIZE)

                    val savedName = saveIncomingStreamToDownloads(rawName) { outStream ->
                        while (received < totalSize) {
                            val toRead = minOf(BUFFER_SIZE.toLong(), totalSize - received).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n <= 0) break
                            outStream.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            received += n
                            if (totalSize > 0) {
                                val pct = ((received * 100) / totalSize).toInt()
                                onProgress(rawName, pct)
                            }
                        }
                    }

                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (expectedSha.isNotEmpty() && !actualSha.equals(expectedSha, ignoreCase = true)) {
                        output.write("HASH_ERR".toByteArray(Charsets.UTF_8))
                        onLog("[ERR] Ошибка контрольной суммы: $rawName")
                    } else {
                        output.write("OK".toByteArray(Charsets.UTF_8))
                        onLog("[FILE] Сохранён в Загрузки/World: $savedName")
                        onFileReceived(sender, savedName, actualSha.take(12))
                    }
                    output.flush()
                }
            } catch (e: Exception) {
                onLog("[ERR] Ошибка приёма: ${e.message}")
            }
        }
    }

    private fun saveIncomingStreamToDownloads(
        fileName: String,
        writer: (java.io.OutputStream) -> Unit
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/World")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    writer(out)
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return fileName
            }
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "World")
        dir.mkdirs()
        var target = File(dir, fileName)
        var idx = 1
        while (target.exists()) {
            val dot = fileName.lastIndexOf('.')
            val baseName = if (dot > 0) fileName.substring(0, dot) else fileName
            val ext = if (dot > 0) fileName.substring(dot) else ""
            target = File(dir, "${baseName}_$idx$ext")
            idx++
        }
        FileOutputStream(target).use { out ->
            writer(out)
        }
        return target.name
    }

    fun sendText(targetIp: String, text: String) {
        if (!isPrivateLanIp(targetIp)) {
            onLog("[BLOCK] Заблокирована отправка в интернет: $targetIp")
            return
        }
        executor.execute {
            try {
                val data = text.toByteArray(Charsets.UTF_8)
                val meta = JSONObject().apply {
                    put("type", "TEXT")
                    put("sender", deviceName)
                    put("size", data.size)
                }.toString().toByteArray(Charsets.UTF_8)

                Socket().use { sock ->
                    sock.connect(InetSocketAddress(targetIp, TRANSFER_PORT), 5000)
                    sock.soTimeout = 5000
                    val out = DataOutputStream(sock.getOutputStream())
                    out.write(MAGIC_HEADER)
                    out.writeInt(meta.size)
                    out.write(meta)
                    out.write(data)
                    out.flush()

                    val ackBuf = ByteArray(16)
                    val n = sock.getInputStream().read(ackBuf)
                    val ack = if (n > 0) String(ackBuf, 0, n, Charsets.UTF_8) else ""
                    if (ack == "OK") {
                        onLog("[CLIPBOARD] Текст отправлен на $targetIp")
                    }
                }
            } catch (e: Exception) {
                onLog("[ERR] Ошибка отправки текста: ${e.message}")
            }
        }
    }

    fun sendFileUri(targetIp: String, uri: Uri) {
        if (!isPrivateLanIp(targetIp)) {
            onLog("[BLOCK] Заблокирована отправка файла в интернет: $targetIp")
            return
        }
        executor.execute {
            try {
                val resolver = context.contentResolver
                var displayName = "file.bin"
                var fileSize = -1L
                resolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (cursor.moveToFirst()) {
                        if (nameIdx >= 0) displayName = cursor.getString(nameIdx) ?: displayName
                        if (sizeIdx >= 0) fileSize = cursor.getLong(sizeIdx)
                    }
                }

                // Считаем SHA-256 и точный размер потока
                val digest = MessageDigest.getInstance("SHA-256")
                var computedSize = 0L
                val buf = ByteArray(BUFFER_SIZE)
                resolver.openInputStream(uri)?.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        digest.update(buf, 0, n)
                        computedSize += n
                    }
                } ?: run {
                    onLog("[ERR] Не удалось прочитать выбранный файл")
                    return@execute
                }
                if (fileSize <= 0) fileSize = computedSize
                val shaHex = digest.digest().joinToString("") { "%02x".format(it) }

                val meta = JSONObject().apply {
                    put("type", "FILE")
                    put("sender", deviceName)
                    put("filename", displayName)
                    put("size", fileSize)
                    put("sha256", shaHex)
                }.toString().toByteArray(Charsets.UTF_8)

                Socket().use { sock ->
                    sock.connect(InetSocketAddress(targetIp, TRANSFER_PORT), 10000)
                    sock.soTimeout = 15000
                    val out = DataOutputStream(sock.getOutputStream())
                    out.write(MAGIC_HEADER)
                    out.writeInt(meta.size)
                    out.write(meta)

                    var sent = 0L
                    resolver.openInputStream(uri)?.use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            sent += n
                            if (fileSize > 0) {
                                onProgress(displayName, ((sent * 100) / fileSize).toInt())
                            }
                        }
                    }
                    out.flush()

                    val ackBuf = ByteArray(16)
                    val n = sock.getInputStream().read(ackBuf)
                    val ack = if (n > 0) String(ackBuf, 0, n, Charsets.UTF_8) else ""
                    if (ack == "OK") {
                        onLog("[FILE] Файл $displayName доставлен на $targetIp")
                    } else {
                        onLog("[ERR] Ошибка подтверждения: $ack")
                    }
                }
            } catch (e: Exception) {
                onLog("[ERR] Ошибка отправки файла: ${e.message}")
            }
        }
    }
}
