package com.dnsswitch.vpn

/**
 * 从 TUN 网卡读到的 IPv4 数据包解析。
 *
 * DNS 接管模式只关心 53 端口；热点/共享模式（[com.dnsswitch.vpn.forward.DirectForwarder]）
 * 还需要 TCP 的 ack / flags / window / 载荷，因此这里一并解析出来。
 * 非 IPv4、IP 分片、头部不完整的包一律返回 null。
 */
class PacketParser {

    class ParsedPacket(
        val protocol: Int,
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dstPort: Int,
        /** UDP 载荷（DNS 报文就在这里面，已拷贝，可安全异步使用） */
        val dnsPayload: ByteArray,
        /** TCP 序列号（构造 RST / 转发改写用） */
        val tcpSeq: Long,
        val tcpAck: Long = 0,
        val tcpFlags: Int = 0,
        val tcpWindow: Int = 0,
        /** TCP 载荷（转发用） */
        val tcpPayload: ByteArray = EMPTY
    )

    companion object {
        const val PROTO_TCP = 6
        const val PROTO_UDP = 17

        private val EMPTY = ByteArray(0)

        fun parseIpv4(buf: ByteArray, len: Int): ParsedPacket? {
            if (len < 20) return null
            if (((buf[0].toInt() shr 4) and 0xF) != 4) return null // 仅处理 IPv4
            val ihl = (buf[0].toInt() and 0x0F) * 4
            if (ihl < 20 || ihl > len) return null
            val totalLen = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            if (totalLen < ihl || totalLen > len) return null
            val fragField = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
            if ((fragField and 0x3FFF) != 0) return null // 分片包丢弃（DNS 查询极小，正常不会分片）
            val proto = buf[9].toInt() and 0xFF
            val srcIp = buf.copyOfRange(12, 16)
            val dstIp = buf.copyOfRange(16, 20)
            return when (proto) {
                PROTO_UDP -> {
                    if (totalLen < ihl + 8) return null
                    val srcPort = portAt(buf, ihl)
                    val dstPort = portAt(buf, ihl + 2)
                    val udpLen = ((buf[ihl + 4].toInt() and 0xFF) shl 8) or (buf[ihl + 5].toInt() and 0xFF)
                    val payloadStart = ihl + 8
                    val payloadLen = minOf(udpLen - 8, totalLen - payloadStart)
                    if (payloadLen < 0) return null
                    ParsedPacket(
                        PROTO_UDP, srcIp, dstIp, srcPort, dstPort,
                        buf.copyOfRange(payloadStart, payloadStart + payloadLen), 0L
                    )
                }
                PROTO_TCP -> {
                    if (totalLen < ihl + 20) return null
                    val srcPort = portAt(buf, ihl)
                    val dstPort = portAt(buf, ihl + 2)
                    val seq = uintAt(buf, ihl + 4)
                    val ack = uintAt(buf, ihl + 8)
                    val dataOffset = ((buf[ihl + 12].toInt() and 0xF0) ushr 4) * 4
                    // 头部长度非法时按 20 处理，避免把选项当载荷
                    val headerLen = if (dataOffset in 20..(totalLen - ihl)) dataOffset else 20
                    val payloadStart = ihl + headerLen
                    val payloadLen = totalLen - payloadStart
                    ParsedPacket(
                        PROTO_TCP, srcIp, dstIp, srcPort, dstPort,
                        EMPTY, seq,
                        tcpAck = ack,
                        tcpFlags = buf[ihl + 13].toInt() and 0xFF,
                        tcpWindow = portAt(buf, ihl + 14),
                        tcpPayload = if (payloadLen > 0) {
                            buf.copyOfRange(payloadStart, payloadStart + payloadLen)
                        } else EMPTY
                    )
                }
                else -> null
            }
        }

        private fun portAt(buf: ByteArray, off: Int): Int =
            ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

        private fun uintAt(buf: ByteArray, off: Int): Long {
            var v = 0L
            for (k in 0 until 4) v = (v shl 8) or (buf[off + k].toLong() and 0xFF)
            return v
        }
    }
}
