package com.dnsswitch.dns

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 直通通道：把查询原样发给「底层物理网络」的 DNS 服务器。
 *
 * 用途：非网页域名（各 App 的接口 / 推送 / 统计）不该被本应用的加密通道改写解析结果，
 * 交给系统原本会用的那台 DNS，App 的行为才和没装本应用时一致。
 *
 * 所有 socket 都必须 protect()，否则查询会绕回自己的 TUN。
 * 服务器列表由服务层按当前物理网络动态提供（Wi-Fi / 流量切换后自动生效）。
 */
class SystemDnsChannel(
    private val serversProvider: () -> List<InetAddress>,
    private val datagramProtector: DatagramProtector = NO_OP_DATAGRAM_PROTECTOR,
    private val socketProtector: SocketProtector = NO_OP_SOCKET_PROTECTOR,
    private val onEvent: (String) -> Unit = {}
) {

    /** 单台超时压到 800ms：直通失败时要尽快退回自己的通道，不能让每条查询都卡几秒 */
    val defaultTimeoutMs = 800L

    private val failures = java.util.concurrent.atomic.AtomicInteger()

    /** 连续失败后暂停直通的截止时间（毫秒时间戳） */
    @Volatile
    private var cooldownUntil = 0L

    /** 最近一次尝试过的服务器，用于把失败原因写清楚 */
    @Volatile
    private var lastServer: String = ""

    /** 熔断中：调用方应据此**跳过**直通，而不是把它当成一次失败 */
    fun isCoolingDown(): Boolean = System.currentTimeMillis() < cooldownUntil

    fun hasServers(): Boolean =
        runCatching { serversProvider().isNotEmpty() }.getOrDefault(false)

    /**
     * @param force true = 绕过熔断。只给「加密通道全挂后的最后一搏」用：
     *   那时已经没有别的路可走，秒回 SERVFAIL 反而比多等 800ms 更糟。
     */
    fun query(
        query: ByteArray,
        timeoutMs: Long = defaultTimeoutMs,
        force: Boolean = false
    ): ByteArray? {
        // 熔断：系统 DNS 连续不可用时，别再让每条查询都付一遍超时
        if (!force && System.currentTimeMillis() < cooldownUntil) return null

        val servers = runCatching { serversProvider() }.getOrDefault(emptyList())
        if (servers.isEmpty()) return null
        // 最后一搏只试一台，别再连着等两台
        for (server in servers.take(if (force) 1 else MAX_SERVERS)) {
            lastServer = server.hostAddress ?: server.toString()
            val r = queryUdp(server, query, timeoutMs) ?: continue
            if (r.size < 12) continue
            // 响应被截断时按协议改用 TCP 重试同一台服务器
            if (isTruncated(r)) {
                val tcp = queryTcp(server, query, timeoutMs)
                if (tcp != null && tcp.size >= 12) {
                    failures.set(0)
                    return tcp
                }
            }
            failures.set(0)
            return r
        }
        onFailed()
        return null
    }

    /** 连续 3 次全失败就暂停 30 秒直通，期间 App 域名直接走本应用通道 */
    private fun onFailed() {
        if (failures.incrementAndGet() < 3) return
        failures.set(0)
        cooldownUntil = System.currentTimeMillis() + COOLDOWN_MS
        val who = if (lastServer.isEmpty()) "" else "（最近一次：$lastServer）"
        onEvent("系统 DNS 连续失败$who，暂停直通 30 秒（App 域名暂时改走本应用通道）")
    }

    private fun queryUdp(server: InetAddress, query: ByteArray, timeoutMs: Long): ByteArray? {
        var socket: DatagramSocket? = null
        return try {
            // DatagramSocket() 绑的是 IPv4 通配地址，往 IPv6 服务器发会直接抛异常
            socket = if (server is java.net.Inet6Address) {
                runCatching { DatagramSocket(0, InetAddress.getByName("::")) }
                    .getOrElse { DatagramSocket() }
            } else {
                DatagramSocket()
            }
            datagramProtector.protect(socket)
            socket.soTimeout = timeoutMs.toInt().coerceIn(300, 5000)
            socket.send(DatagramPacket(query, query.size, server, PORT))
            val buf = ByteArray(4096)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            if (resp.length < 12) null else buf.copyOf(resp.length)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun queryTcp(server: InetAddress, query: ByteArray, timeoutMs: Long): ByteArray? {
        var socket: Socket? = null
        return try {
            socket = Socket()
            socketProtector.protect(socket)
            val t = timeoutMs.toInt().coerceIn(300, 5000)
            socket.connect(InetSocketAddress(server, PORT), t)
            socket.soTimeout = t
            val out = socket.getOutputStream()
            out.write(byteArrayOf((query.size shr 8).toByte(), query.size.toByte()))
            out.write(query)
            out.flush()
            val inp = socket.getInputStream()
            val lenBuf = TraditionalDnsChannel.readFully(inp, 2) ?: return null
            val rlen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
            if (rlen < 12 || rlen > 65535) return null
            TraditionalDnsChannel.readFully(inp, rlen)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun isTruncated(msg: ByteArray): Boolean = (msg[2].toInt() and 0x02) != 0

    private companion object {
        const val PORT = 53
        /** 单次最多试几台：4 台全超时就是 6 秒，实际 2 台不通基本可以判定这条路过不去 */
        const val MAX_SERVERS = 2
        const val COOLDOWN_MS = 30_000L
    }
}
