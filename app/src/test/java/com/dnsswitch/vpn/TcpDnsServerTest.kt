package com.dnsswitch.vpn

import com.dnsswitch.dns.DnsMessage
import com.dnsswitch.vpn.forward.PacketCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

/**
 * TCP DNS 服务的协议级验证：手搓 SYN / 数据段 / FIN，检查我们回出去的报文。
 *
 * 这条路径的意义见 [TcpDnsServer] 的注释——它是「响应被截断后客户端改用 TCP 重试」的唯一出口，
 * 一旦回错序列号，客户端只会看到连接卡死。
 */
class TcpDnsServerTest {

    private val clientIp = byteArrayOf(10, 111, 222.toByte(), 1)
    private val serverIp = byteArrayOf(10, 111, 222.toByte(), 2)
    private val clientPort = 40000

    private val directExecutor = Executor { it.run() }

    private fun parse(pkt: ByteArray): PacketParser.ParsedPacket {
        val p = PacketParser.parseIpv4(pkt, pkt.size)
        assertNotNull("构造的测试报文应能被解析", p)
        return p!!
    }

    private fun clientSegment(
        seq: Int,
        ack: Int,
        flags: Int,
        payload: ByteArray = ByteArray(0)
    ): PacketParser.ParsedPacket = parse(
        PacketCodec.tcpSegment(
            srcIp = clientIp, dstIp = serverIp,
            srcPort = clientPort, dstPort = 53,
            seq = seq, ack = ack, flags = flags,
            window = 65535, payload = payload
        )
    )

    @Test
    fun syn_isAnsweredWithSynAck_ackingClientSeqPlusOne() {
        val out = ArrayList<ByteArray>()
        val srv = TcpDnsServer({ out += it }, directExecutor, { q -> DnsMessage.buildServfail(q) }, {})

        srv.handle(clientSegment(seq = 1000, ack = 0, flags = PacketCodec.FLAG_SYN))
        assertEquals(1, out.size)

        val synAck = parse(out[0])
        assertEquals(53, synAck.srcPort)
        assertEquals(clientPort, synAck.dstPort)
        assertTrue(synAck.tcpFlags and PacketCodec.FLAG_SYN != 0)
        assertTrue(synAck.tcpFlags and PacketCodec.FLAG_ACK != 0)
        // 必须确认客户端 SYN 消耗的那个序号，否则客户端会认为握手失败
        assertEquals(1001L, synAck.tcpAck)
    }

    @Test
    fun retransmittedSyn_reusesSameIss() {
        val out = ArrayList<ByteArray>()
        val srv = TcpDnsServer({ out += it }, directExecutor, { q -> DnsMessage.buildServfail(q) }, {})
        srv.handle(clientSegment(1000, 0, PacketCodec.FLAG_SYN))
        srv.handle(clientSegment(1000, 0, PacketCodec.FLAG_SYN))
        assertEquals(2, out.size)
        assertEquals(parse(out[0]).tcpSeq, parse(out[1]).tcpSeq)
    }

    @Test
    fun queryOverTcp_isSplitIntoSegmentsAndClosedWithFin() {
        val out = ArrayList<ByteArray>()
        val query = DnsMessage.buildQuery("api.bilibili.com", DnsMessage.TYPE_A)
        val response = ByteArray(3000) { 0x41 } // 强制分段：> MSS
        response[0] = query[0]; response[1] = query[1]
        var resolved = 0
        val srv = TcpDnsServer({ out += it }, directExecutor, { resolved++; response }, {})

        srv.handle(clientSegment(1000, 0, PacketCodec.FLAG_SYN))
        val iss = parse(out[0]).tcpSeq.toInt()
        out.clear()

        val framed = ByteArray(2 + query.size)
        framed[0] = (query.size shr 8).toByte()
        framed[1] = query.size.toByte()
        query.copyInto(framed, 2)

        srv.handle(
            clientSegment(
                seq = 1001, ack = iss + 1,
                flags = PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH,
                payload = framed
            )
        )

        assertEquals("应只解析一次", 1, resolved)
        // 至少要有一条 ACK、若干数据段、一条 FIN
        assertTrue("输出段数应 >= 3，实际 ${out.size}", out.size >= 3)

        val parsed = out.map { parse(it) }
        val dataSegs = parsed.filter { it.tcpPayload.isNotEmpty() }
        assertTrue("3000 字节应被切成多段", dataSegs.size >= 2)
        assertTrue("每段不得超过 MSS", dataSegs.all { it.tcpPayload.size <= 1200 })

        // 拼起来必须与「长度前缀 + 报文」逐字节一致
        val rebuilt = dataSegs.fold(ByteArray(0)) { acc, p -> acc + p.tcpPayload }
        assertEquals(2 + response.size, rebuilt.size)
        assertEquals(response.size, ((rebuilt[0].toInt() and 0xFF) shl 8) or (rebuilt[1].toInt() and 0xFF))
        assertTrue(rebuilt.copyOfRange(2, rebuilt.size).contentEquals(response))

        val fin = parsed.last()
        assertTrue("最后一段应是 FIN", fin.tcpFlags and PacketCodec.FLAG_FIN != 0)
        // 数据段序号必须连续，否则客户端会丢段
        for (i in 1 until dataSegs.size) {
            val prev = dataSegs[i - 1]
            assertEquals(
                (prev.tcpSeq + prev.tcpPayload.size) and 0xFFFFFFFFL,
                dataSegs[i].tcpSeq
            )
        }
    }

    @Test
    fun duplicateDataSegment_isAckedButNotResolvedTwice() {
        val out = ArrayList<ByteArray>()
        val query = DnsMessage.buildQuery("www.example.com", DnsMessage.TYPE_A)
        val framed = byteArrayOf((query.size shr 8).toByte(), query.size.toByte()) + query
        var resolved = 0
        val srv = TcpDnsServer({ out += it }, directExecutor, { resolved++; DnsMessage.buildServfail(it) }, {})

        srv.handle(clientSegment(1000, 0, PacketCodec.FLAG_SYN))
        val iss = parse(out[0]).tcpSeq.toInt()
        srv.handle(clientSegment(1001, iss + 1, PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH, framed))
        srv.handle(clientSegment(1001, iss + 1, PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH, framed))

        assertEquals(1, resolved)
    }

    @Test
    fun straySegment_getsRstInsteadOfHanging() {
        val out = ArrayList<ByteArray>()
        val srv = TcpDnsServer({ out += it }, directExecutor, { q -> DnsMessage.buildServfail(q) }, {})
        srv.handle(clientSegment(5000, 0, PacketCodec.FLAG_ACK or PacketCodec.FLAG_PSH, ByteArray(4)))
        assertEquals(1, out.size)
        assertTrue(parse(out[0]).tcpFlags and PacketCodec.FLAG_RST != 0)
    }
}
