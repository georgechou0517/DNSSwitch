package com.dnsswitch.dns

import com.dnsswitch.config.TraditionalConfig
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 传统 DNS 通道：UDP/TCP，服务器 IPv4 / IPv6 与端口完全自定义。
 *
 * 同时填了 IPv4 与 IPv6 时先走 IPv4，失败自动改用 IPv6（与「智能分流」的通道级
 * 故障转移是两层：这里解决同一通道内部的地址级回退）。
 */
class TraditionalDnsChannel(
    private val cfg: TraditionalConfig,
    private val socketProtector: SocketProtector,
    private val datagramProtector: DatagramProtector
) : DnsChannel {

    override val type = ChannelType.TRADITIONAL
    override val defaultTimeoutMs = if (cfg.useTcp) 2500L else 2000L

    override fun query(query: ByteArray, timeoutMs: Long): ByteArray? {
        val targets = ArrayList<String>(2)
        if (cfg.hasV4) targets += cfg.server
        if (cfg.hasV6) targets += cfg.serverV6
        if (targets.isEmpty()) return null

        val primary = queryTargets(targets, query, timeoutMs, cfg.useTcp)
        if (primary != null) return primary

        // 配置的传输方式全失败时换另一种再试一次：不少网络只封 UDP 53（或只封 TCP 53），
        // 用户界面上的 UDP/TCP 选项不该变成"选错就彻底不通"
        val alt = !cfg.useTcp
        note("${protoName(cfg.useTcp)} 全部失败，改用 ${protoName(alt)} 重试")
        return queryTargets(targets, query, Math.min(timeoutMs, 1500L), alt)
    }

    private fun protoName(tcp: Boolean) = if (tcp) "TCP" else "UDP"

    private fun queryTargets(
        targets: List<String>,
        query: ByteArray,
        timeoutMs: Long,
        useTcp: Boolean
    ): ByteArray? {
        for (t in targets) {
            val r = if (useTcp) queryTcp(t, query, timeoutMs) else queryUdp(t, query, timeoutMs)
            if (r == null || r.size < 12) continue
            // 响应被截断（TC 位）时改用同一地址的 TCP 重试
            if (!useTcp && DnsMessage.isTruncated(r)) {
                val tcp = queryTcp(t, query, timeoutMs)
                if (tcp != null && tcp.size >= 12) return tcp
            }
            return r
        }
        return null
    }

    private fun queryUdp(server: String, query: ByteArray, timeoutMs: Long): ByteArray? {
        var socket: DatagramSocket? = null
        return try {
            val addr = InetAddress.getByName(server)
            // Java 的 DatagramSocket() 绑定的是 IPv4 通配地址，往 IPv6 地址发会直接抛异常
            // （而 Socket 是双栈的，于是同一个服务器「TCP 正常、UDP 报错」——曾因此误判为网络问题）
            socket = if (addr is java.net.Inet6Address) {
                // 个别网络禁用了 IPv6，绑定 :: 会失败 → 退回默认 socket（随后 send 会报错并记日志）
                runCatching { DatagramSocket(0, InetAddress.getByName("::")) }
                    .getOrElse { DatagramSocket() }
            } else {
                DatagramSocket()
            }
            datagramProtector.protect(socket)
            socket.soTimeout = timeoutMs.toInt().coerceIn(500, 10000)
            socket.send(DatagramPacket(query, query.size, addr, cfg.port))
            val buf = ByteArray(4096)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            if (resp.length < 12) {
                note("UDP 响应过短（${resp.length} 字节，$server:${cfg.port}）")
                return null
            }
            buf.copyOf(resp.length)
        } catch (e: Exception) {
            note("UDP 查询失败（$server:${cfg.port}，${timeoutMs}ms）：${describe(e)}")
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    /** 异常原因写进日志页：这类失败以前被静默吞掉，只能看到「失败」却不知道是超时还是被拒 */
    @Volatile
    override var lastError: String? = null
        private set

    private fun note(msg: String) {
        lastError = msg
        if (errorLogs.incrementAndGet() <= MAX_ERROR_LOGS) DnsStats.system("传统 DNS $msg")
    }

    private fun describe(e: Exception): String {
        val m = e.message
        return if (m.isNullOrBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: $m"
    }

    private fun queryTcp(server: String, query: ByteArray, timeoutMs: Long): ByteArray? {
        var socket: Socket? = null
        return try {
            socket = Socket()
            socketProtector.protect(socket)
            val t = timeoutMs.toInt().coerceIn(500, 10000)
            socket.connect(InetSocketAddress(InetAddress.getByName(server), cfg.port), t)
            socket.soTimeout = t
            val out = socket.getOutputStream()
            out.write(byteArrayOf((query.size shr 8).toByte(), query.size.toByte()))
            out.write(query)
            out.flush()
            val inp = socket.getInputStream()
            val lenBuf = readFully(inp, 2) ?: return null
            val rlen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
            if (rlen < 12 || rlen > 65535) return null
            readFully(inp, rlen)
        } catch (e: Exception) {
            note("TCP 查询失败（$server:${cfg.port}）：${describe(e)}")
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private val errorLogs = java.util.concurrent.atomic.AtomicInteger()

    companion object {
        /** 同一通道最多往日志页写几条失败原因，别把 100 条的环刷满 */
        private const val MAX_ERROR_LOGS = 5

        fun readFully(input: InputStream, n: Int): ByteArray? {
            val buf = ByteArray(n)
            var read = 0
            while (read < n) {
                val r = input.read(buf, read, n - read)
                if (r < 0) return null
                read += r
            }
            return buf
        }
    }
}
