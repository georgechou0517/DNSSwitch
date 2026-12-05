package com.dnsswitch.vpn.forward

import android.util.Log
import com.dnsswitch.vpn.PacketParser
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * UDP 透明转发。
 *
 * 按下行方向的五元组建流表：首次见到某个 (源 IP, 源端口, 目的 IP, 目的端口) 时新建一个
 * 已 `protect()` 的 DatagramSocket（保证它的出站流量不再进自己的 TUN，否则成环），
 * 之后该流的载荷原样转发，回包改写源/目的地址后写回 TUN。
 *
 * 无 NAT：回包源地址仍是目的服务器，客户端看到的就是它原本要访问的那个地址。
 */
internal class UdpRelay(
    private val mtu: Int,
    private val writeToTun: (ByteArray) -> Unit,
    private val protector: (DatagramSocket) -> Boolean
) {

    private companion object {
        const val TAG = "DNSSwitch"
        const val MAX_FLOWS = 256
        const val IDLE_TIMEOUT_MS = 120_000L
        const val MAX_DATAGRAM = 65535
    }

    private data class Key(val srcIp: Int, val srcPort: Int, val dstIp: Int, val dstPort: Int)

    private class Flow(
        val key: Key,
        val clientIp: ByteArray,
        val clientPort: Int,
        val serverIp: ByteArray,
        val serverPort: Int,
        val serverAddr: InetAddress,
        val socket: DatagramSocket
    ) {
        @Volatile
        var lastActive = System.currentTimeMillis()

        @Volatile
        var closed = false
    }

    private val flows = ConcurrentHashMap<Key, Flow>()
    private val io = Executors.newCachedThreadPool { r ->
        Thread(r, "udp-relay").apply { isDaemon = true }
    }
    private val reaper: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "udp-reap").apply { isDaemon = true }
        }
    private val dropped = AtomicLong()

    init {
        reaper.scheduleWithFixedDelay({ reap() }, 20, 20, TimeUnit.SECONDS)
    }

    fun handle(p: PacketParser.ParsedPacket) {
        val key = Key(
            PacketCodec.ipToInt(p.srcIp), p.srcPort,
            PacketCodec.ipToInt(p.dstIp), p.dstPort
        )
        val flow = flows[key] ?: create(key, p)
        if (flow == null) {
            dropped.incrementAndGet()
            return
        }
        flow.lastActive = System.currentTimeMillis()
        try {
            flow.socket.send(
                DatagramPacket(p.dnsPayload, p.dnsPayload.size, flow.serverAddr, flow.serverPort)
            )
        } catch (e: Exception) {
            Log.d(TAG, "UDP 转发失败（${flow.serverPort}）：${e.message}")
            closeFlow(flow)
        }
    }

    private fun create(key: Key, p: PacketParser.ParsedPacket): Flow? {
        if (flows.size >= MAX_FLOWS) {
            Log.d(TAG, "UDP 流数已达上限 $MAX_FLOWS，丢弃新流")
            return null
        }
        return try {
            val socket = DatagramSocket()
            if (!protector(socket)) {
                socket.close()
                Log.w(TAG, "UDP 上游 socket 无法 protect，放弃该流")
                return null
            }
            val flow = Flow(
                key = key,
                clientIp = p.srcIp,
                clientPort = p.srcPort,
                serverIp = p.dstIp,
                serverPort = p.dstPort,
                serverAddr = InetAddress.getByAddress(p.dstIp),
                socket = socket
            )
            flows[key] = flow
            io.execute { readLoop(flow) }
            flow
        } catch (e: Exception) {
            Log.d(TAG, "创建 UDP 流失败：${e.message}")
            null
        }
    }

    private fun readLoop(flow: Flow) {
        val buf = ByteArray(MAX_DATAGRAM)
        try {
            while (!flow.closed) {
                val packet = DatagramPacket(buf, buf.size)
                flow.socket.receive(packet)
                if (packet.length <= 0) continue
                flow.lastActive = System.currentTimeMillis()
                val payload = buf.copyOfRange(0, packet.length)
                // 回程：源 = 上游服务器，目的 = 原始客户端
                val packets = PacketCodec.udpDatagrams(
                    srcIp = flow.serverIp, dstIp = flow.clientIp,
                    srcPort = flow.serverPort, dstPort = flow.clientPort,
                    payload = payload, mtu = mtu
                )
                for (out in packets) writeToTun(out)
            }
        } catch (e: Exception) {
            if (!flow.closed) Log.d(TAG, "UDP 读循环退出：${e.message}")
        } finally {
            closeFlow(flow)
        }
    }

    private fun reap() {
        val now = System.currentTimeMillis()
        for (flow in flows.values) {
            if (now - flow.lastActive > IDLE_TIMEOUT_MS) closeFlow(flow)
        }
    }

    private fun closeFlow(flow: Flow) {
        if (flow.closed) return
        flow.closed = true
        runCatching { flow.socket.close() }
        flows.remove(flow.key)
    }

    fun activeCount(): Int = flows.size

    fun droppedCount(): Long = dropped.get()

    fun closeAll() {
        for (flow in flows.values) closeFlow(flow)
        flows.clear()
        reaper.shutdownNow()
        io.shutdownNow()
    }
}
