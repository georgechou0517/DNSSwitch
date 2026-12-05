package com.dnsswitch.vpn

import com.dnsswitch.dns.DnsMessage
import com.dnsswitch.vpn.forward.PacketCodec
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * TUN 内的极简 TCP DNS 服务：一次连接处理一条查询（长度前缀 + 报文，RFC 7766 的简化版）。
 *
 * 为什么必须有它：客户端收到 TC=1（响应被截断）时**必须**能改用 TCP 重试。
 * 早期实现直接对 TCP 53 回 RST——于是「答案大 → 截断 → TCP 重试 → 被 RST」这条链上
 * 的域名永远解析不出来（典型现象：浏览器正常、某些 App 的 CDN 域名死活加载不出来），
 * 而把传统 DNS 切成 TCP 又"恰好"能绕开（上游不再返回 TC）。
 *
 * 不实现重传/拥塞控制：对端是本机 socket，TUN 侧丢包极少；
 * 真丢了就是客户端超时重发查询，代价可接受。分段、ACK、FIN 按序发齐即可。
 */
internal class TcpDnsServer(
    private val writeToTun: (ByteArray) -> Unit,
    private val executor: Executor,
    /** 复用主解析链路（三通道 + 域名分流），不要在 TCP 路径上另起一套 */
    private val resolve: (ByteArray) -> ByteArray?,
    private val onEvent: (String) -> Unit
) {

    private class Conn(
        val key: String,
        val clientIp: ByteArray,
        val clientPort: Int,
        val serverIp: ByteArray,
        val serverPort: Int,
        val iss: Int
    ) {
        var clientNext: Int = 0
        var sndNext: Int = 0
        val buf = ByteArrayOutputStream(512)
        var expectedLen: Int = -1
        var answered: Boolean = false
        /** 应答已发完（含 FIN）：此时只等客户端收尾，不能再回 RST */
        var closing: Boolean = false
        var lastActive: Long = System.currentTimeMillis()
    }

    private val conns = ConcurrentHashMap<String, Conn>()
    private val announced = AtomicInteger()
    private val seqSeed = AtomicInteger((Math.random() * 0xFFFF).toInt())

    fun handle(p: PacketParser.ParsedPacket) {
        val flags = p.tcpFlags
        val seq = p.tcpSeq.toInt()
        val key = keyOf(p)

        if (flags and PacketCodec.FLAG_RST != 0) {
            conns.remove(key)
            return
        }
        val syn = flags and PacketCodec.FLAG_SYN != 0
        val ack = flags and PacketCodec.FLAG_ACK != 0

        // 握手：重传的 SYN 复用同一个 ISS，否则客户端会认为序列号错乱
        if (syn && !ack) {
            val existing = conns[key]
            if (existing != null) {
                sendSynAck(existing)
                return
            }
            sweepIfNeeded()
            if (conns.size >= MAX_CONN) {
                conns.values.minByOrNull { it.lastActive }?.let { conns.remove(it.key) }
            }
            val c = Conn(key, p.srcIp, p.srcPort, p.dstIp, p.dstPort, nextIss())
            c.clientNext = seq + 1
            c.sndNext = c.iss + 1
            conns[key] = c
            sendSynAck(c)
            return
        }

        val c = conns[key]
        if (c == null) {
            // 不属于任何已知连接：按关闭端口回 RST，让客户端快速失败（而不是干等）
            writeToTun(ResponseBuilder.buildTcpRst(p, p.dstIp))
            return
        }
        c.lastActive = System.currentTimeMillis()

        if (c.closing) {
            // 应答与 FIN 已经发完，客户端此时回来的 ACK/FIN 必须被吸收：
            // 若当成"未知连接"回 RST，客户端会把刚收到的应答一并丢弃
            if (flags and (PacketCodec.FLAG_FIN or PacketCodec.FLAG_RST) != 0) conns.remove(key)
            return
        }

        val payload = p.tcpPayload
        if (payload.isNotEmpty()) {
            val end = seq + payload.size
            when {
                seq == c.clientNext -> {
                    c.clientNext = end
                    // 先 ACK 再解析：反过来的话（同步执行器/快响应时）客户端可能先收到数据再收到 ACK
                    sendAck(c)
                    append(c, payload)
                }
                // 重复段（我们已收过）：补一个 ACK，别重复入账
                seq + payload.size <= c.clientNext -> sendAck(c)
                else -> sendAck(c)
            }
            return
        }

        if (flags and PacketCodec.FLAG_FIN != 0) {
            c.clientNext = seq + 1
            sendAck(c)
            conns.remove(key)
        }
    }

    fun close() {
        conns.clear()
    }

    /** 收数据：先读 2 字节长度，再攒够整条报文 */
    private fun append(c: Conn, data: ByteArray) {
        if (c.answered) return
        c.buf.write(data)
        val all = c.buf.toByteArray()
        if (c.expectedLen < 0 && all.size >= 2) {
            c.expectedLen = ((all[0].toInt() and 0xFF) shl 8) or (all[1].toInt() and 0xFF)
        }
        val want = c.expectedLen
        if (want in 12..65535 && all.size >= 2 + want) {
            c.answered = true
            val query = all.copyOfRange(2, 2 + want)
            executor.execute { answer(c, query) }
        }
    }

    private fun answer(c: Conn, query: ByteArray) {
        val t0 = System.currentTimeMillis()
        val response = try {
            resolve(query)
        } catch (e: Exception) {
            null
        } ?: DnsMessage.buildServfail(query)
        val ms = System.currentTimeMillis() - t0
        if (announced.get() < MAX_ANNOUNCE) {
            announced.incrementAndGet()
            onEvent("TCP DNS ${DnsMessage.questionDomain(query)} 已应答（${response.size} 字节，${ms}ms）")
        }

        val framed = ByteArray(2 + response.size)
        framed[0] = (response.size shr 8).toByte()
        framed[1] = response.size.toByte()
        response.copyInto(framed, 2)

        synchronized(c) {
            var off = 0
            while (off < framed.size) {
                val n = minOf(MSS, framed.size - off)
                val last = off + n >= framed.size
                writeToTun(
                    PacketCodec.tcpSegment(
                        srcIp = c.serverIp, dstIp = c.clientIp,
                        srcPort = c.serverPort, dstPort = c.clientPort,
                        seq = c.sndNext, ack = c.clientNext,
                        flags = PacketCodec.FLAG_ACK or (if (last) PacketCodec.FLAG_PSH else 0),
                        window = WINDOW, payload = framed.copyOfRange(off, off + n)
                    )
                )
                c.sndNext += n
                off += n
            }
            // 一条查询答完就关：客户端若要再问会新建连接
            writeToTun(
                PacketCodec.tcpSegment(
                    srcIp = c.serverIp, dstIp = c.clientIp,
                    srcPort = c.serverPort, dstPort = c.clientPort,
                    seq = c.sndNext, ack = c.clientNext,
                    flags = PacketCodec.FLAG_FIN or PacketCodec.FLAG_ACK,
                    window = WINDOW, payload = ByteArray(0)
                )
            )
            c.sndNext += 1
            c.closing = true
        }
    }

    private fun sendSynAck(c: Conn) {
        synchronized(c) {
            writeToTun(
                PacketCodec.tcpSegment(
                    srcIp = c.serverIp, dstIp = c.clientIp,
                    srcPort = c.serverPort, dstPort = c.clientPort,
                    seq = c.iss, ack = c.clientNext,
                    flags = PacketCodec.FLAG_SYN or PacketCodec.FLAG_ACK,
                    window = WINDOW, payload = ByteArray(0), mss = MSS
                )
            )
        }
    }

    private fun sendAck(c: Conn) {
        synchronized(c) {
            writeToTun(
                PacketCodec.tcpSegment(
                    srcIp = c.serverIp, dstIp = c.clientIp,
                    srcPort = c.serverPort, dstPort = c.clientPort,
                    seq = c.sndNext, ack = c.clientNext,
                    flags = PacketCodec.FLAG_ACK,
                    window = WINDOW, payload = ByteArray(0)
                )
            )
        }
    }

    /** 顺手清理长时间没动静的半开连接（客户端消失、握手没走完等） */
    private fun sweepIfNeeded() {
        if (conns.size < MAX_CONN / 2) return
        val now = System.currentTimeMillis()
        conns.entries.removeAll { now - it.value.lastActive > IDLE_TIMEOUT_MS }
    }

    private fun nextIss(): Int = seqSeed.incrementAndGet()

    private fun keyOf(p: PacketParser.ParsedPacket): String =
        "${ip(p.srcIp)}:${p.srcPort}"

    private fun ip(b: ByteArray): String =
        "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}." +
            "${b[2].toInt() and 0xFF}.${b[3].toInt() and 0xFF}"

    private companion object {
        /** 单段载荷：留余量避免 IP 分片 */
        const val MSS = 1200
        const val WINDOW = 65535
        const val MAX_CONN = 64
        const val MAX_ANNOUNCE = 10
        const val IDLE_TIMEOUT_MS = 15_000L
    }
}
