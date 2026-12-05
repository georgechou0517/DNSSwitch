package com.dnsswitch.vpn.forward

import com.dnsswitch.vpn.PacketParser
import org.json.JSONObject
import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 直连转发器 —— 热点/共享模式的"非 DNS 流量"出口。
 *
 * 只在热点模式下创建：VPN 申请了默认路由（0.0.0.0/0），本机与下游设备的全部流量都会进 TUN，
 * 非 53 端口的包交给这里做透明直连（相当于 Clash 里只有 DIRECT 出站的那个简化版）。
 *
 * 设计要点：
 * - **无 NAT**：回包源地址保持原始目的地址，客户端完全无感；
 * - 所有上游 socket 必须 `protect()`，否则出站流量再进 TUN 会成环；
 * - 只做直连，不做任何代理协议；DNS 仍由 DnsResolver 走三通道，不经此处。
 */
class DirectForwarder(
    mtu: Int,
    private val writeToTun: (ByteArray) -> Unit,
    socketProtector: (Socket) -> Boolean,
    datagramProtector: (DatagramSocket) -> Boolean,
    /** VPN 接口自身的地址（本机流量用它做源地址），用于区分"本机"与"下游设备" */
    private val localSourceIp: Int,
    /** 目的 IP → 已解析过的域名（空列表 = 不认识这个地址） */
    private val lookupDomains: (String) -> List<String>,
    /** 域名是否属于「网页」：白名单命中或形态判定 */
    private val isWebDomain: (String) -> Boolean,
    /** 上报给「日志」页的事件：下游探测、连接失败、连接淘汰等 */
    private val onEvent: (String) -> Unit
) {

    private val udp = UdpRelay(mtu, writeToTun, datagramProtector)
    private val tcp = TcpRelay(writeToTun, socketProtector, onEvent)

    private val udpPackets = AtomicLong()
    private val tcpPackets = AtomicLong()

    /** 见过的非本机源地址（即下游设备的 IP），用于"下游确实被接管"的诊断 */
    private val downstreamSources = ConcurrentHashMap.newKeySet<Int>()

    /** 按域名判定后的包计数：网页（走本应用链路）/ App（原样直连） */
    private val webPackets = AtomicLong()
    private val appPackets = AtomicLong()

    /**
     * 目的 IP → 是否网页。逐包查域名太浪费（VPN 路径上每秒可能上千包），
     * 所以只在第一次见到某个目的地时判定一次；DNS 结果有 TTL，这里跟着刷新即可。
     */
    private val webCache = ConcurrentHashMap<String, Boolean>()

    /** 已上报过的判定条数（日志环只有 100 条，不能刷满） */
    private val announcedCount = AtomicLong()

    @Volatile
    private var announced = false

    fun handle(p: PacketParser.ParsedPacket) {
        val src = PacketCodec.ipToInt(p.srcIp)
        if (src != localSourceIp) {
            downstreamSources.add(src)
            if (!announced) {
                announced = true
                onEvent("检测到下游设备流量（源 ${ipString(p.srcIp)}）——共享流量已进入隧道")
            }
        }
        // 按目的 IP 反查域名：能查到就按「网页 / App」归类，查不到按 App 处理（保守，不改写它）
        val dstIp = ipString(p.dstIp)
        val cached = webCache[dstIp]
        val web: Boolean
        if (cached != null) {
            web = cached
        } else {
            val domains = lookupDomains(dstIp)
            web = domains.any { isWebDomain(it) }
            if (webCache.size >= MAX_WEB_CACHE) webCache.clear()
            webCache[dstIp] = web
            announceOnce(dstIp, domains, web)
        }
        if (web) webPackets.incrementAndGet() else appPackets.incrementAndGet()

        when (p.protocol) {
            PacketParser.PROTO_UDP -> {
                udpPackets.incrementAndGet()
                udp.handle(p)
            }
            PacketParser.PROTO_TCP -> {
                tcpPackets.incrementAndGet()
                tcp.handle(p)
            }
        }
    }

    /**
     * 判定结果只上报有限条：日志环只有 100 条，刷满了会把真正的查询记录挤掉。
     * 这里的措辞要与真实行为一致——接管后所有包都由本应用转发，
     * 判定决定的是「用哪条 DNS、计入哪一类」，不是「包经不经过本应用」。
     */
    private fun announceOnce(dstIp: String, domains: List<String>, web: Boolean) {
        if (announcedCount.get() >= MAX_ANNOUNCE) return
        announcedCount.incrementAndGet()
        if (web) {
            val name = domains.firstOrNull { isWebDomain(it) } ?: domains.firstOrNull() ?: dstIp
            onEvent("网页流量 $name（$dstIp）→ 加密 DNS + 本应用链路")
        } else {
            val name = domains.firstOrNull()
            onEvent(
                if (name != null) "App 流量 $name（$dstIp）→ 系统 DNS + 原样直连"
                else "未识别域名 $dstIp → 按 App 流量原样直连"
            )
        }
    }

    fun statsJson(): JSONObject = JSONObject()
        .put("udpPackets", udpPackets.get())
        .put("tcpPackets", tcpPackets.get())
        .put("udpFlows", udp.activeCount())
        .put("udpDropped", udp.droppedCount())
        .put("tcpConns", tcp.activeCount())
        .put("webPackets", webPackets.get())
        .put("appPackets", appPackets.get())
        .put("knownDests", webCache.size)
        .put("tcpEvicted", tcp.evictedCount())
        .put("tcpFailed", tcp.failedCount())
        .put("downstreamHosts", downstreamSources.size)

    fun close() {
        udp.closeAll()
        tcp.closeAll()
        downstreamSources.clear()
        webCache.clear()
    }

    private companion object {
        const val MAX_ANNOUNCE = 24
        const val MAX_WEB_CACHE = 1024
    }

    private fun ipString(ip: ByteArray): String =
        "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}." +
            "${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"
}
