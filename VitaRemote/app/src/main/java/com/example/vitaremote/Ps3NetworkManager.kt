package com.example.vitaremote

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext

data class Ps3Host(
    val address: InetAddress,
    val hostId: String,
    val hostName: String,
    val hostType: String
)

sealed class HandshakeResult {
    data class Accepted(val statusLine: String, val headers: Map<String, String>) : HandshakeResult()
    data class Rejected(val statusLine: String) : HandshakeResult()
    data class Error(val message: String) : HandshakeResult()
}

class Ps3NetworkManager(private val context: Context) {

    companion object {
        val DISCOVERY_PORTS = intArrayOf(9295, 9296, 9297)
        const val CONTROL_PORT = 9293
        const val INPUT_PORT = 9296
        const val VIDEO_LOCAL_PORT = 50000
        const val USER_AGENT = "PSVita/2.00 (PCH-2000; RemotePlay)"
        const val CLIENT_MODEL = "PCH-2000"
        private const val SRCH = "SRCH * HTTP/1.1\r\ndevice-discovery-protocol-version:00030010\r\n\r\n"
    }

    private var inputSocket: DatagramSocket? = null
    private var videoSocket: DatagramSocket? = null
    private var seq = 0

    // ---------------------------------------------------------------- Discovery

    suspend fun discover(timeoutMs: Long = 6000): Ps3Host? = withContext(Dispatchers.IO) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("vita-remote-discovery").apply {
            setReferenceCounted(false); acquire()
        }
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 400
                bind(InetSocketAddress(0))
            }
            val payload = SRCH.toByteArray(Charsets.US_ASCII)
            val targets = broadcastAddresses()
            val deadline = System.currentTimeMillis() + timeoutMs
            var lastSend = 0L
            val buf = ByteArray(2048)

            while (coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                if (now - lastSend > 1000) {
                    for (addr in targets) for (port in DISCOVERY_PORTS) {
                        runCatching { socket.send(DatagramPacket(payload, payload.size, addr, port)) }
                    }
                    lastSend = now
                }
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    parseDiscoveryResponse(pkt)?.let { return@withContext it }
                } catch (_: SocketTimeoutException) {
                    // tekrar dene
                }
            }
            null
        } finally {
            socket?.close()
            if (lock.isHeld) lock.release()
        }
    }

    private fun parseDiscoveryResponse(pkt: DatagramPacket): Ps3Host? {
        val text = String(pkt.data, 0, pkt.length, Charsets.US_ASCII)
        val lines = text.split("\r\n", "\n")
        if (lines.isEmpty() || !lines[0].startsWith("HTTP/1.1 200")) return null
        val map = lines.drop(1).mapNotNull {
            val i = it.indexOf(':')
            if (i > 0) it.substring(0, i).trim().lowercase() to it.substring(i + 1).trim() else null
        }.toMap()
        val type = map["host-type"] ?: ""
        if (type.isNotEmpty() && !type.equals("PS3", ignoreCase = true)) return null
        return Ps3Host(
            address = pkt.address,
            hostId = map["host-id"] ?: "unknown",
            hostName = map["host-name"] ?: "PS3",
            hostType = type.ifEmpty { "PS3" }
        )
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val b = ia.broadcast
                    if (b is Inet4Address) result += b
                }
            }
        }
        result += InetAddress.getByName("255.255.255.255")
        return result.toList()
    }

    // ---------------------------------------------------------------- Handshake

    /**
     * PS Vita (PCH-2000) taklidi ile HTTP/1.1 el sıkışma isteği gönderir.
     * NOT: Gerçek PS3 Remote Play kayıt (registration) süreci AES/RSA tabanlı
     * Sony'ye özel anahtarlar gerektirir; bu fonksiyon yalnızca başlık/istek iskeletidir.
     */
    suspend fun handshake(host: Ps3Host, pin: String): HandshakeResult = withContext(Dispatchers.IO) {
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host.address, CONTROL_PORT), 4000)
                s.soTimeout = 5000
                val request = buildString {
                    append("GET /sce/rp/regist HTTP/1.1\r\n")
                    append("Host: ${host.address.hostAddress}:$CONTROL_PORT\r\n")
                    append("User-Agent: $USER_AGENT\r\n")
                    append("Accept: */*\r\n")
                    append("Connection: close\r\n")
                    append("Client-Type: Vita\r\n")
                    append("Client-Model: $CLIENT_MODEL\r\n")
                    append("Client-Id: ${host.hostId}\r\n")
                    append("Pairing-PIN: $pin\r\n")
                    append("\r\n")
                }
                s.getOutputStream().apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }

                val reader = s.getInputStream().bufferedReader(Charsets.US_ASCII)
                val status = reader.readLine() ?: return@withContext HandshakeResult.Error("Boş yanıt")
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                }
                if (status.contains(" 200")) HandshakeResult.Accepted(status, headers)
                else HandshakeResult.Rejected(status)
            }
        } catch (e: Exception) {
            HandshakeResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    // ---------------------------------------------------------------- Input (UDP)

    fun openInput(host: Ps3Host) {
        closeInput()
        inputSocket = DatagramSocket().apply { connect(host.address, INPUT_PORT) }
        seq = 0
    }

    fun sendControllerState(state: ControllerState) {
        val s = inputSocket ?: return
        val data = state.toPacket(seq++)
        runCatching { s.send(DatagramPacket(data, data.size)) }
    }

    fun closeInput() {
        inputSocket?.close(); inputSocket = null
    }

    // ---------------------------------------------------------------- Video (UDP)

    fun openVideo(): DatagramSocket {
        closeVideo()
        return DatagramSocket(null).apply {
            reuseAddress = true
            receiveBufferSize = 1 shl 20
            soTimeout = 500
            bind(InetSocketAddress(VIDEO_LOCAL_PORT))
            videoSocket = this
        }
    }

    fun closeVideo() {
        videoSocket?.close(); videoSocket = null
    }

    fun shutdown() {
        closeInput(); closeVideo()
    }
}
