package com.dnsswitch.vpn.forward

import com.dnsswitch.vpn.Checksum
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PacketCodec：IPv4/UDP/TCP 报文构造、UDP 分片、序列号回绕比较 */
class PacketCodecTest {

    private val client = byteArrayOf(192.toByte(), 168.toByte(), 43, 20)
    private val server = byteArrayOf(8, 8, 8, 8)

    private fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32(b: ByteArray, off: Int): Long {
        var v = 0L
        for (k in 0 until 4) v = (v shl 8) or (b[off + k].toLong() and 0xFF)
        return v
    }

    /** 伪头部 + 传输层段的重算校验和；报文中已含正确校验和时结果应为 0 */
    private fun pseudoSum(src: ByteArray, dst: ByteArray, proto: Int, seg: ByteArray): Int {
        val buf = ByteArray(12 + seg.size)
        src.copyInto(buf, 0)
        dst.copyInto(buf, 4)
        buf[9] = proto.toByte()
        buf[10] = (seg.size ushr 8).toByte()
        buf[11] = seg.size.toByte()
        seg.copyInto(buf, 12)
        return Checksum.compute(buf, 0, buf.size)
    }

    @Test
    fun udpDatagram_singlePacket_headersAndChecksums() {
        val payload = ByteArray(20) { it.toByte() }
        val pkts = PacketCodec.udpDatagrams(
            srcIp = server, dstIp = client,
            srcPort = 53, dstPort = 40000,
            payload = payload, mtu = 1500
        )

        assertEquals(1, pkts.size)
        val p = pkts[0]
        assertEquals(0x45, p[0].toInt() and 0xFF)
        assertEquals(PacketCodec.PROTO_UDP, p[9].toInt() and 0xFF)
        assertEquals(20 + 8 + payload.size, p.size)
        assertEquals(20 + 8 + payload.size, u16(p, 2)) // IP total length
        assertArrayEquals(server, p.copyOfRange(12, 16))
        assertArrayEquals(client, p.copyOfRange(16, 20))
        assertEquals(0, Checksum.compute(p, 0, 20))
        assertEquals(0, u16(p, 6)) // 不分片

        assertEquals(53, u16(p, 20))
        assertEquals(40000, u16(p, 22))
        assertEquals(8 + payload.size, u16(p, 24))
        assertArrayEquals(payload, p.copyOfRange(28, p.size))

        assertEquals(0, pseudoSum(server, client, PacketCodec.PROTO_UDP, p.copyOfRange(20, p.size)))
    }

    @Test
    fun udpDatagram_largePayload_fragmentsReassemble() {
        val payload = ByteArray(4000) { (it and 0xFF).toByte() }
        val mtu = 1000
        val pkts = PacketCodec.udpDatagrams(
            srcIp = server, dstIp = client,
            srcPort = 5000, dstPort = 6000,
            payload = payload, mtu = mtu
        )

        assertTrue("应拆成多个分片", pkts.size >= 5)
        pkts.forEach { assertTrue("每个分片不超过 MTU", it.size <= mtu) }

        // 除最后一片都置 MF
        pkts.dropLast(1).forEach { assertTrue((u16(it, 6) and 0x2000) != 0) }
        assertEquals(0, u16(pkts.last(), 6) and 0x2000)

        // 同一数据报的分片共用 IP ID
        val id = u16(pkts[0], 4)
        pkts.forEach { assertEquals(id, u16(it, 4)) }

        // 分片偏移连续、以 8 字节为单位
        var expected = 0
        for (p in pkts) {
            assertEquals(expected / 8, u16(p, 6) and 0x1FFF)
            expected += p.size - 20
        }

        // 重组后应还原出完整 UDP 数据报（8 字节头 + 原始载荷）
        val body = pkts.map { it.copyOfRange(20, it.size) }.reduce { a, b -> a + b }
        assertEquals(8 + payload.size, body.size)
        assertArrayEquals(payload, body.copyOfRange(8, body.size))
        // 校验和只在首片，且按完整数据报计算
        assertEquals(0, pseudoSum(server, client, PacketCodec.PROTO_UDP, body))
    }

    @Test
    fun tcpSegment_synAck_carriesMssOption() {
        val seg = PacketCodec.tcpSegment(
            srcIp = server, dstIp = client,
            srcPort = 80, dstPort = 50000,
            seq = 1000, ack = 2000,
            flags = PacketCodec.FLAG_SYN or PacketCodec.FLAG_ACK,
            window = 65535, payload = ByteArray(0), mss = 1400
        )

        assertEquals(20 + 24, seg.size) // IP 20 + TCP 20 + MSS 选项 4
        val tcp = seg.copyOfRange(20, seg.size)
        assertEquals(6, (tcp[12].toInt() and 0xF0) ushr 4) // data offset = 24/4
        assertEquals(PacketCodec.FLAG_SYN or PacketCodec.FLAG_ACK, tcp[13].toInt() and 0xFF)
        assertEquals(1000L, u32(tcp, 4))
        assertEquals(2000L, u32(tcp, 8))
        assertEquals(65535, u16(tcp, 14))
        assertEquals(2, tcp[20].toInt()) // MSS kind
        assertEquals(4, tcp[21].toInt()) // MSS length
        assertEquals(1400, u16(tcp, 22))

        assertEquals(0, Checksum.compute(seg, 0, 20))
        assertEquals(0, pseudoSum(server, client, PacketCodec.PROTO_TCP, tcp))
        assertArrayEquals(server, seg.copyOfRange(12, 16))
        assertArrayEquals(client, seg.copyOfRange(16, 20))
    }

    @Test
    fun tcpSegment_withPayload_noOption() {
        val payload = ByteArray(100) { it.toByte() }
        val seg = PacketCodec.tcpSegment(
            srcIp = server, dstIp = client,
            srcPort = 443, dstPort = 50000,
            seq = 10, ack = 20,
            flags = PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH,
            window = 32768, payload = payload
        )

        assertEquals(20 + 20 + payload.size, seg.size)
        val tcp = seg.copyOfRange(20, seg.size)
        assertEquals(5, (tcp[12].toInt() and 0xF0) ushr 4)
        assertEquals(PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH, tcp[13].toInt() and 0xFF)
        assertEquals(32768, u16(tcp, 14))
        assertArrayEquals(payload, tcp.copyOfRange(20, tcp.size))
        assertEquals(0, pseudoSum(server, client, PacketCodec.PROTO_TCP, tcp))
    }

    @Test
    fun tcpRstFor_mirrorsIncomingSequence() {
        val rst = PacketCodec.tcpRstFor(
            clientIp = client, clientPort = 50000,
            serverIp = server, serverPort = 443,
            incomingSeq = 100, incomingAck = 700,
            incomingFlags = PacketCodec.FLAG_ACK,
            incomingPayloadLen = 0
        )

        val tcp = rst.copyOfRange(20, rst.size)
        assertEquals(PacketCodec.FLAG_RST or PacketCodec.FLAG_ACK, tcp[13].toInt() and 0xFF)
        // 入站带 ACK：RST 的 seq 取入站 ack，ack 取入站 seq
        assertEquals(700L, u32(tcp, 4))
        assertEquals(100L, u32(tcp, 8))
        assertArrayEquals(server, rst.copyOfRange(12, 16))
        assertArrayEquals(client, rst.copyOfRange(16, 20))
        assertEquals(0, pseudoSum(server, client, PacketCodec.PROTO_TCP, tcp))
    }

    @Test
    fun seq_comparisonSurvivesWraparound() {
        assertTrue(Seq.lt(0, 10))
        assertFalse(Seq.lt(10, 0))
        // 跨越 2^32 回绕点：0xFFFFFFFB 在 0x00000005 之前
        assertTrue(Seq.lt(-5, 5))
        assertTrue(Seq.gt(5, -5))
        assertFalse(Seq.gt(-5, 5))
        // 相邻回绕
        assertTrue(Seq.lt(Int.MAX_VALUE, Int.MIN_VALUE))
        assertTrue(Seq.gt(Int.MIN_VALUE, Int.MAX_VALUE))
        assertTrue(Seq.le(7, 7))
    }

    @Test
    fun ipConversion_roundTrip() {
        assertEquals(0xC0A82B14.toInt(), PacketCodec.ipToInt(client))
        assertArrayEquals(client, PacketCodec.intToIp(PacketCodec.ipToInt(client)))
        assertArrayEquals(server, PacketCodec.intToIp(PacketCodec.ipToInt(server)))
        // 高位为 1 的地址不能被符号扩展破坏
        val high = byteArrayOf(200.toByte(), 100, 50, 25)
        assertEquals(0xC8643219.toInt(), PacketCodec.ipToInt(high))
        assertArrayEquals(high, PacketCodec.intToIp(PacketCodec.ipToInt(high)))
    }
}
