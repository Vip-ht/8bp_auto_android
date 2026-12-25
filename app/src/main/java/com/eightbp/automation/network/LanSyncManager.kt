package com.eightbp.automation.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

enum class DeviceRole(val displayName: String) {
    DEV1("Máy 1 (Gửi yêu cầu)"),
    DEV2("Máy 2 (Nhận yêu cầu)")
}

enum class ConnectionState(val label: String) {
    DISCONNECTED("Chưa kết nối"),
    LISTENING("Đang chờ máy kia kết nối..."),
    CONNECTING("Đang kết nối..."),
    CONNECTED("Đã ghép đôi LAN")
}

data class PeerInfo(
    val name: String,
    val role: DeviceRole,
    val ip: String
)

data class DiscoveredHost(
    val name: String,
    val ip: String,
    val role: DeviceRole
)

class LanSyncManager {

    companion object {
        const val TCP_PORT = 8989
        const val UDP_DISCOVERY_PORT = 8990
        private const val HEARTBEAT_INTERVAL_MS = 2000L
        private const val HEARTBEAT_TIMEOUT_MS = 6500L
        private const val DISCOVERY_MAGIC = "8BP_AUTO_DISCOVERY"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _peerInfo = MutableStateFlow<PeerInfo?>(null)
    val peerInfo: StateFlow<PeerInfo?> = _peerInfo

    private val _discoveredHosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveredHost>> = _discoveredHosts

    @Volatile
    var localRole: DeviceRole = DeviceRole.DEV1

    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null
    private var writer: BufferedWriter? = null

    private var acceptJob: Job? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var udpResponderJob: Job? = null

    @Volatile
    private var lastPeerActivityMs = 0L

    // Kênh & bộ đệm nhận trạng thái / ID / lệnh từ máy kia
    private val stateSignals = ConcurrentHashMap<String, Channel<Boolean>>()
    private val idSignals = ConcurrentHashMap<Int, Channel<String>>()

    var onLog: ((String) -> Unit)? = null
    var onRemoteStartRequested: ((deeplink: String, loops: Int) -> Unit)? = null
    var onRemoteStopRequested: ((reason: String) -> Unit)? = null
    var onRemoteResetRequested: ((loop: Int, reason: String) -> Unit)? = null
    var onPeerLost: ((reason: String) -> Unit)? = null

    fun getLocalIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: "0.0.0.0"
                    }
                }
            }
            "0.0.0.0"
        } catch (e: Exception) {
            "0.0.0.0"
        }
    }

    fun startAsHost() {
        disconnect()
        _connectionState.value = ConnectionState.LISTENING
        onLog?.invoke("[LAN] Đang mở cổng $TCP_PORT chờ thiết bị còn lại...")

        startUdpDiscoveryResponder()

        acceptJob = scope.launch {
            try {
                val srv = ServerSocket(TCP_PORT)
                serverSocket = srv
                val sock = srv.accept()
                onLog?.invoke("[LAN] Có thiết bị kết nối từ ${sock.inetAddress.hostAddress}")
                setupConnectedSocket(sock)
            } catch (e: Exception) {
                if (isActive) {
                    onLog?.invoke("[LAN] Lỗi Host: ${e.message}")
                    handleDisconnect("Host stopped")
                }
            }
        }
    }

    fun connectToHost(hostIp: String) {
        disconnect()
        _connectionState.value = ConnectionState.CONNECTING
        onLog?.invoke("[LAN] Đang kết nối tới $hostIp:$TCP_PORT...")

        acceptJob = scope.launch {
            try {
                val sock = Socket()
                sock.connect(java.net.InetSocketAddress(hostIp, TCP_PORT), 5000)
                setupConnectedSocket(sock)
            } catch (e: Exception) {
                onLog?.invoke("[LAN] Không thể kết nối tới $hostIp: ${e.message}")
                handleDisconnect("Connect failed")
            }
        }
    }

    fun scanLanHosts(context: Context) {
        scope.launch {
            val found = mutableListOf<DiscoveredHost>()
            _discoveredHosts.value = emptyList()
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiManager?.createMulticastLock("8bp_discovery")
            lock?.acquire()

            var udp: DatagramSocket? = null
            try {
                udp = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 1200
                }
                val reqBytes = "$DISCOVERY_MAGIC|SCAN".toByteArray()
                val packet = DatagramPacket(
                    reqBytes,
                    reqBytes.size,
                    InetAddress.getByName("255.255.255.255"),
                    UDP_DISCOVERY_PORT
                )
                udp.send(packet)

                val deadline = System.currentTimeMillis() + 2000L
                val buf = ByteArray(512)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val resp = DatagramPacket(buf, buf.size)
                        udp.receive(resp)
                        val msg = String(resp.data, 0, resp.length)
                        val parts = msg.split("|")
                        if (parts.size >= 4 && parts[0] == DISCOVERY_MAGIC && parts[1] == "HERE") {
                            val ip = resp.address.hostAddress ?: continue
                            if (ip == getLocalIpAddress()) continue
                            val name = parts[2]
                            val role = runCatching { DeviceRole.valueOf(parts[3]) }.getOrDefault(DeviceRole.DEV1)
                            if (found.none { it.ip == ip }) {
                                found.add(DiscoveredHost(name, ip, role))
                                _discoveredHosts.value = found.toList()
                            }
                        }
                    } catch (_: Exception) {
                        // Hết timeout mỗi lần receive
                    }
                }
            } catch (e: Exception) {
                onLog?.invoke("[LAN] Lỗi quét LAN: ${e.message}")
            } finally {
                udp?.close()
                if (lock?.isHeld == true) lock.release()
            }
        }
    }

    private fun startUdpDiscoveryResponder() {
        udpResponderJob?.cancel()
        udpResponderJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(UDP_DISCOVERY_PORT).apply {
                    broadcast = true
                }
                val buf = ByteArray(256)
                while (isActive) {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val text = String(pkt.data, 0, pkt.length)
                    if (text.startsWith("$DISCOVERY_MAGIC|SCAN")) {
                        val reply = "$DISCOVERY_MAGIC|HERE|${Build.MODEL}|${localRole.name}".toByteArray()
                        val replyPkt = DatagramPacket(reply, reply.size, pkt.address, pkt.port)
                        socket.send(replyPkt)
                    }
                }
            } catch (_: Exception) {
                // Socket đóng khi dừng host
            } finally {
                socket?.close()
            }
        }
    }

    private fun setupConnectedSocket(socket: Socket) {
        clientSocket = socket
        socket.tcpNoDelay = true
        writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        lastPeerActivityMs = System.currentTimeMillis()
        _connectionState.value = ConnectionState.CONNECTED

        sendHello()

        readerJob = scope.launch {
            try {
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                while (isActive) {
                    val line = reader.readLine() ?: break
                    lastPeerActivityMs = System.currentTimeMillis()
                    handleIncomingMessage(line)
                }
            } catch (e: Exception) {
                if (isActive) {
                    onLog?.invoke("[LAN] Mất luồng đọc từ máy kia: ${e.message}")
                }
            } finally {
                val wasConnected = _connectionState.value == ConnectionState.CONNECTED
                handleDisconnect("Socket closed")
                if (wasConnected) {
                    onPeerLost?.invoke("Thiết bị kia đã ngắt kết nối")
                }
            }
        }

        heartbeatJob = scope.launch {
            while (isActive && _connectionState.value == ConnectionState.CONNECTED) {
                sendJson(JSONObject().apply {
                    put("type", "PING")
                    put("ts", System.currentTimeMillis())
                })
                delay(HEARTBEAT_INTERVAL_MS)
                val elapsed = System.currentTimeMillis() - lastPeerActivityMs
                if (elapsed > HEARTBEAT_TIMEOUT_MS) {
                    onLog?.invoke("[LAN] Heartbeat timeout (${elapsed}ms)! Máy kia không phản hồi.")
                    handleDisconnect("Heartbeat timeout")
                    onPeerLost?.invoke("Quá thời gian phản hồi từ máy kia (Timeout)")
                    break
                }
            }
        }
    }

    private fun handleIncomingMessage(raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }

        when (json.optString("type")) {
            "HELLO" -> {
                val roleStr = json.optString("role", DeviceRole.DEV2.name)
                val peerRole = runCatching { DeviceRole.valueOf(roleStr) }.getOrDefault(DeviceRole.DEV2)
                val peerName = json.optString("name", "Android")
                val ip = clientSocket?.inetAddress?.hostAddress.orEmpty()
                _peerInfo.value = PeerInfo(peerName, peerRole, ip)
                onLog?.invoke("[LAN] Đã ghép đôi với $peerName ($ip) - Vai trò: ${peerRole.displayName}")
            }

            "PING" -> {
                sendJson(JSONObject().apply {
                    put("type", "PONG")
                    put("ts", json.optLong("ts"))
                })
            }

            "PONG" -> {
                // lastPeerActivityMs đã được cập nhật khi nhận dòng
            }

            "START" -> {
                val link = json.optString("deeplink")
                val loops = json.optInt("loops", 25)
                onRemoteStartRequested?.invoke(link, loops)
            }

            "STOP" -> {
                val reason = json.optString("reason", "Máy kia đã bấm Dừng")
                onRemoteStopRequested?.invoke(reason)
            }

            "STATE" -> {
                val loop = json.optInt("loop", -1)
                val state = json.optString("state")
                val key = "$loop:$state"
                stateSignals.getOrPut(key) { Channel(Channel.CONFLATED) }.trySend(true)
            }

            "ID_DATA" -> {
                val loop = json.optInt("loop", -1)
                val id = json.optString("id")
                if (id.isNotBlank()) {
                    idSignals.getOrPut(loop) { Channel(Channel.CONFLATED) }.trySend(id)
                }
            }

            "RESET_SYNC" -> {
                val loop = json.optInt("loop", -1)
                val reason = json.optString("reason", "Lỗi thao tác")
                onRemoteResetRequested?.invoke(loop, reason)
            }
        }
    }

    fun sendHello() {
        sendJson(JSONObject().apply {
            put("type", "HELLO")
            put("role", localRole.name)
            put("name", Build.MODEL)
        })
    }

    fun sendStart(deeplink: String, loops: Int) {
        sendJson(JSONObject().apply {
            put("type", "START")
            put("deeplink", deeplink)
            put("loops", loops)
        })
    }

    fun sendStop(reason: String = "Người dùng bấm Dừng") {
        sendJson(JSONObject().apply {
            put("type", "STOP")
            put("reason", reason)
        })
    }

    fun sendState(loop: Int, state: String) {
        sendJson(JSONObject().apply {
            put("type", "STATE")
            put("loop", loop)
            put("state", state)
        })
    }

    fun sendIdData(loop: Int, id: String) {
        sendJson(JSONObject().apply {
            put("type", "ID_DATA")
            put("loop", loop)
            put("id", id)
        })
    }

    fun sendResetSync(loop: Int, reason: String) {
        sendJson(JSONObject().apply {
            put("type", "RESET_SYNC")
            put("loop", loop)
            put("reason", reason)
        })
    }

    suspend fun awaitPeerState(
        loop: Int,
        state: String,
        timeoutMs: Long = 20000L,
        isStopped: () -> Boolean
    ): Boolean {
        val key = "$loop:$state"
        val channel = stateSignals.getOrPut(key) { Channel(Channel.CONFLATED) }
        val result = withTimeoutOrNull(timeoutMs) {
            while (!isStopped() && _connectionState.value == ConnectionState.CONNECTED) {
                val received = channel.tryReceive().getOrNull()
                if (received == true) return@withTimeoutOrNull true
                delay(150L)
            }
            false
        }
        return result == true
    }

    suspend fun awaitIdData(
        loop: Int,
        timeoutMs: Long = 20000L,
        isStopped: () -> Boolean
    ): String? {
        val channel = idSignals.getOrPut(loop) { Channel(Channel.CONFLATED) }
        return withTimeoutOrNull(timeoutMs) {
            while (!isStopped() && _connectionState.value == ConnectionState.CONNECTED) {
                val id = channel.tryReceive().getOrNull()
                if (!id.isNullOrBlank()) return@withTimeoutOrNull id
                delay(150L)
            }
            null
        }
    }

    fun clearLoopSignals() {
        stateSignals.clear()
        idSignals.clear()
    }

    private fun sendJson(obj: JSONObject) {
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val w = writer ?: return@withContext
                    synchronized(w) {
                        w.write(obj.toString())
                        w.newLine()
                        w.flush()
                    }
                } catch (_: Exception) {
                    // Lỗi ghi sẽ được reader/heartbeat xử lý
                }
            }
        }
    }

    private fun handleDisconnect(reason: String) {
        _connectionState.value = ConnectionState.DISCONNECTED
        _peerInfo.value = null
        runCatching { readerJob?.cancel() }
        runCatching { heartbeatJob?.cancel() }
        runCatching { udpResponderJob?.cancel() }
        runCatching { clientSocket?.close() }
        runCatching { serverSocket?.close() }
        clientSocket = null
        serverSocket = null
        writer = null
    }

    fun disconnect() {
        runCatching { acceptJob?.cancel() }
        handleDisconnect("Manual disconnect")
        clearLoopSignals()
    }
}
