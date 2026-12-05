package com.dnsswitch.vpn.forward

import com.dnsswitch.vpn.Checksum
import java.util.concurrent.atomic.AtomicInteger

/**
 * 构造写回 TUN 的 IPv4 报文（UDP / TCP），以及 TCP 序列号比较工具。
 *
 * 与 `vpn.ResponseBuilder` 的分工：ResponseBuilder 只负责 DNS 应答（源地址固定为虚拟 DNS），
 * 这里服务「透明转发」——源/目的地址完全由调用方给出，UDP 载荷按 MTU 自动分片。
 *
 * 两者都只做报文拼装，不持有状态，因此可以单独做 JVM 单测。
 */
object PacketCodec {

    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    const val FLAG_FIN = 0x01
    const val FLAG_SYN = 0x02
    const val FLAG_RST = 0x04
    const val FLAG_PSH = 0x08
    const val FLAG_ACK = 0x10

    private const val IP_HEADER_LEN = 20
    private const val MF_FLAG = 0x2000
    private const val MAX_UDP_PAYLOAD = 65507
    private const val DEFAULT_TTL = 64

    private val ipIdSeq = AtomicInteger((Math.random() * 65535).toInt())

    fun nextIpId(): Int = ipIdSeq.updateAndGet { (it + 1) and 0xFFFF }

    /** 4 字节 IPv4 转 Int（用于流表键，避免字符串拼接） */
    fun ipToInt(ip: ByteArray): Int =
        ((ip[0].toInt() and 0xFF) shl 24) or
            ((ip[1].toInt() and 0xFF) shl 16) or
            ((ip[2].toInt() and 0xFF) shl 8) or
            (ip[3].toInt() and 0xFF)

    fun intToIp(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(),
        (v ushr 16).toByte(),
        (v ushr 8).toByte(),
        v.toByte()
    )

    /**
     * 构造 UDP 报文列表。单个 IP 包放得下就返回 1 个；超过 [mtu] 则按 8 字节边界分片。
     * 校验和按完整 UDP 数据报计算（分片只在首片携带，符合协议要求）。
     */
    fun udpDatagrams(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
        mtu: Int
    ): List<ByteArray> {
        if (payload.size > MAX_UDP_PAYLOAD) return emptyList()
        val udpLen = 8 + payload.size
        val udp = ByteArray(udpLen)
        putShort(udp, 0, srcPort)
        putShort(udp, 2, dstPort)
        putShort(udp, 4, udpLen)
        payload.copyInto(udp, 8)
        putShort(udp, 6, transportChecksum(srcIp, dstIp, PROTO_UDP, udp))

        if (IP_HEADER_LEN + udpLen <= mtu) {
            return listOf(ipPacket(srcIp, dstIp, PROTO_UDP, udp, 0, 0, nextIpId()))
        }

        // 分片：每片载荷必须是 8 的倍数；分片偏移以 8 字节为单位
        val chunkSize = ((mtu - IP_HEADER_LEN) / 8) * 8
        if (chunkSize < 8) return emptyList()
        val ipId = nextIpId()
        val out = ArrayList<ByteArray>((udp.size / chunkSize) + 2)
        var offset = 0
        while (offset < udp.size) {
            val end = minOf(offset + chunkSize, udp.size)
            val more = end < udp.size
            out.add(
                ipPacket(
                    srcIp, dstIp, PROTO_UDP, udp.copyOfRange(offset, end),
                    if (more) MF_FLAG else 0, offset / 8, ipId
                )
            )
            offset = end
        }
        return out
    }

    /**
     * 构造单个 TCP 段（不分片，调用方需保证 payload ≤ MSS）。
     * [mss] 非空时在头部追加 MSS 选项——只在 SYN-ACK 中需要。
     */
    fun tcpSegment(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seq: Int,
        ack: Int,
        flags: Int,
        window: Int,
        payload: ByteArray,
        mss: Int? = null
    ): ByteArray {
        val optLen = if (mss != null) 4 else 0
        val segLen = 20 + optLen + payload.size
        val seg = ByteArray(segLen)
        putShort(seg, 0, srcPort)
        putShort(seg, 2, dstPort)
        putInt(seg, 4, seq)
        putInt(seg, 8, ack)
        val dataOffset = (20 + optLen) ushr 2
        seg[12] = (dataOffset shl 4).toByte()
        seg[13] = flags.toByte()
        putShort(seg, 14, window)
        // 16..17 校验和占位，18..19 紧急指针
        if (mss != null) {
            seg[20] = 2 // kind = MSS
            seg[21] = 4 // length
            putShort(seg, 22, mss)
        }
        payload.copyInto(seg, 20 + optLen)
        putShort(seg, 16, transportChecksum(srcIp, dstIp, PROTO_TCP, seg))
        return ipPacket(srcIp, dstIp, PROTO_TCP, seg, 0, 0, nextIpId())
    }

    /** 针对一条入站 TCP 段构造 RST（关闭端口 / 无匹配连接时的标准行为） */
    fun tcpRstFor(
        clientIp: ByteArray,
        clientPort: Int,
        serverIp: ByteArray,
        serverPort: Int,
        incomingSeq: Int,
        incomingAck: Int,
        incomingFlags: Int,
        incomingPayloadLen: Int
    ): ByteArray {
        // 若入站段带 ACK，RST 的 seq 取它的 ack（对端可接受）；否则 seq=0、ack 累加序号
        val seq = if (incomingFlags and FLAG_ACK != 0) incomingAck else 0
        val ack = incomingSeq + incomingPayloadLen +
            (if (incomingFlags and FLAG_SYN != 0) 1 else 0) +
            (if (incomingFlags and FLAG_FIN != 0) 1 else 0)
        val flags = if (incomingFlags and FLAG_ACK != 0) FLAG_RST or FLAG_ACK else FLAG_RST
        return tcpSegment(
            srcIp = serverIp,
            dstIp = clientIp,
            srcPort = serverPort,
            dstPort = clientPort,
            seq = seq,
            ack = ack,
            flags = flags,
            window = 0,
            payload = ByteArray(0)
        )
    }

    /** 构造 IPv4 包（不校验 payload 长度，调用方负责不超过 MTU） */
    fun ipPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        proto: Int,
        payload: ByteArray,
        fragFlags: Int,
        fragOffset: Int,
        ipId: Int
    ): ByteArray {
        val total = IP_HEADER_LEN + payload.size
        val pkt = ByteArray(total)
        pkt[0] = 0x45 // version 4, IHL 5
        pkt[1] = 0
        putShort(pkt, 2, total)
        putShort(pkt, 4, ipId and 0xFFFF)
        putShort(pkt, 6, ((fragFlags and 0xE000) or (fragOffset and 0x1FFF)))
        pkt[8] = DEFAULT_TTL.toByte()
        pkt[9] = proto.toByte()
        srcIp.copyInto(pkt, 12)
        dstIp.copyInto(pkt, 16)
        putShort(pkt, 10, Checksum.compute(pkt, 0, IP_HEADER_LEN))
        payload.copyInto(pkt, IP_HEADER_LEN)
        return pkt
    }

    /** 伪头部 + 传输层报文的校验和（UDP / TCP 通用） */
    private fun transportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        proto: Int,
        segment: ByteArray
    ): Int {
        val buf = ByteArray(12 + segment.size)
        srcIp.copyInto(buf, 0)
        dstIp.copyInto(buf, 4)
        buf[9] = proto.toByte()
        putShort(buf, 10, segment.size)
        segment.copyInto(buf, 12)
        var sum = Checksum.compute(buf, 0, buf.size)
        if (sum == 0) sum = 0xFFFF // 0 表示"无校验和"，避免歧义
        return sum
    }

    private fun putShort(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v ushr 8).toByte()
        buf[off + 1] = v.toByte()
    }

    private fun putInt(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v ushr 24).toByte()
        buf[off + 1] = (v ushr 16).toByte()
        buf[off + 2] = (v ushr 8).toByte()
        buf[off + 3] = v.toByte()
    }
}

/**
 * TCP 序列号回绕比较。
 *
 * 序列号是 32 位无符号数，会回绕；直接用 `<` 会在回绕点出错。
 * 差值转成有符号整数后比较，对「差值 < 2^31」的场景是正确语义（RFC 1982 序列号算术）。
 */
object Seq {
    fun lt(a: Int, b: Int): Boolean = (a - b) < 0
    fun le(a: Int, b: Int): Boolean = (a - b) <= 0
    fun gt(a: Int, b: Int): Boolean = (a - b) > 0
}
