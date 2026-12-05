package com.dnsswitch.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.dnsswitch.MainActivity
import com.dnsswitch.R
import com.dnsswitch.config.ConfigManager
import com.dnsswitch.config.PresetManager
import com.dnsswitch.config.WhitelistManager
import com.dnsswitch.dns.BootstrapDns
import com.dnsswitch.dns.Bootstrapper
import com.dnsswitch.dns.ChannelType
import com.dnsswitch.dns.DatagramProtector
import com.dnsswitch.dns.DnsMessage
import com.dnsswitch.dns.DnsResolver
import com.dnsswitch.dns.DnsStats
import com.dnsswitch.dns.SocketProtector
import com.dnsswitch.dns.SystemDnsChannel
import com.dnsswitch.dns.WebDomain
import com.dnsswitch.dns.ResolvedDomainMap
import com.dnsswitch.vpn.forward.DirectForwarder
import com.dnsswitch.vpn.forward.PacketCodec
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * DNS 接管服务。
 *
 * 工作原理：建立虚拟网卡（TUN），把自己声明为系统 DNS 服务器（10.111.222.2），
 * 所有 App 的 DNS 查询都会进入 TUN；解析后把响应包写回 TUN。
 * 上游连接通过 protect() 绕过自身 TUN，避免环路。
 */
class DnsVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.dnsswitch.action.START"
        const val ACTION_STOP = "com.dnsswitch.action.STOP"

        /**
         * 虚拟网卡地址 / 虚拟 DNS 服务器地址（仅本机内部使用）。
         *
         * 注意：DNS 服务器地址必须落在接口网段内——接口用 10.111.222.1/24、路由 10.111.222.0/24。
         * 早期版本用「/32 接口地址 + 指向 10.111.222.2 的 /32 路由」，路由目标不在接口网段内，
         * 部分 ROM 会拒绝该路由，导致 establish() 失败、服务静默退出（表现为点了启动没反应）。
         */
        const val TUN_ADDRESS = "10.111.222.1"
        const val FAKE_DNS = "10.111.222.2"
        const val DNS_SUBNET = "10.111.222.0"
        const val TUN_PREFIX = 24
        const val MTU = 1500

        private const val TAG = "DNSSwitch"

        /** START_STICKY 被系统重启后最多自动恢复次数（避免配置非法时无限重试） */
        private const val MAX_AUTO_RESTARTS = 3

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "dnsswitch_status"
        private const val DNS_PORT = 53

        /** 底层 DNS 服务器列表的缓存时长（网络切换后最多 10 秒跟上） */
        private const val DNS_CACHE_MS = 10_000L

        @Volatile
        var isRunning = false
            private set

        /**
         * 接管模式（原热点/共享模式）的转发器，仅接管模式非空。
         * 放在伴生对象里是因为 [statusJson] 是静态方法，UI 每次拉状态都要能读到实时计数。
         */
        @Volatile
        private var forwarder: DirectForwarder? = null

        /** 推送给 WebView 的状态 JSON */
        fun statusJson(): String {
            val cfg = ConfigManager.config
            val o = JSONObject()
            o.put("running", isRunning)
            o.put(
                "state",
                if (isRunning) "running" else if (DnsStats.lastError != null) "error" else "stopped"
            )
            o.put("lastError", DnsStats.lastError ?: "")
            o.put("strategy", cfg.strategy.id)
            o.put("strategyLabel", cfg.strategy.label)
            o.put("totalQueries", DnsStats.totalQueries())
            val started = DnsStats.vpnStartedAt()
            o.put("vpnStartedAt", started)
            o.put("uptimeSec", if (started > 0) (System.currentTimeMillis() - started) / 1000 else 0)
            val channels = JSONArray()
            for (t in ChannelType.entries) {
                val s = DnsStats.statOf(t)
                val c = JSONObject()
                c.put("type", t.id)
                c.put(
                    "enabled", when (t) {
                        ChannelType.TRADITIONAL -> cfg.traditional.enabled
                        ChannelType.DOH -> cfg.doh.enabled
                        ChannelType.DOT -> cfg.dot.enabled
                    }
                )
                c.put("queries", s.queries)
                c.put("failures", s.failures)
                c.put("avgMs", s.avgMs)
                channels.put(c)
            }
            o.put("channels", channels)
            val servers = JSONArray()
            if (cfg.traditional.enabled) {
                val proto = if (cfg.traditional.useTcp) " (TCP)" else " (UDP)"
                if (cfg.traditional.hasV4) {
                    servers.put(cfg.traditional.server + ":" + cfg.traditional.port + proto)
                }
                if (cfg.traditional.hasV6) {
                    servers.put("[" + cfg.traditional.serverV6 + "]:" + cfg.traditional.port + proto)
                }
            }
            if (cfg.doh.enabled) servers.put(cfg.doh.url)
            if (cfg.dot.enabled) servers.put(cfg.dot.server + ":" + cfg.dot.port + " (DoT)")
            o.put("activeServers", servers)
            o.put("hotspot", cfg.hotspot)
            val hs = JSONObject().put("enabled", cfg.hotspot)
            forwarder?.let { hs.put("stats", it.statsJson()) }
            o.put("hotspotStats", hs)
            return o.toString()
        }

        fun testChannel(type: ChannelType): String = DnsResolver.testChannel(type)
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var outStream: FileOutputStream? = null
    private var autoRestarts = 0
    private val writeLock = Any()
    // DNS 查询都是毫秒级短任务，8 条线程足够；线程栈在内存吃紧的设备上是实打实的开销
    private val executor = Executors.newFixedThreadPool(8)
    private lateinit var resolver: DnsResolver

    /** TUN 内的 TCP DNS 服务：没有它，响应被截断（TC=1）的域名一律解析失败 */
    private var tcpDns: TcpDnsServer? = null

    /** 主机名型上游的引导解析器（VPN 运行期间生效） */
    private var bootstrapper: Bootstrapper? = null

    private fun ipBytes(s: String): ByteArray {
        val p = s.split(".")
        return byteArrayOf(
            p[0].toInt().toByte(), p[1].toInt().toByte(),
            p[2].toInt().toByte(), p[3].toInt().toByte()
        )
    }

    private fun ipString(ip: ByteArray): String =
        "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}." +
            "${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"

    /** 域名 → IPv4 的短期映射：用于按目的 IP 反查「这是谁」，从而按域名判定 */
    private val domainMap = ResolvedDomainMap()

    /** 本次运行是否处于接管模式（启动时读配置，改动需重启服务生效） */
    @Volatile
    private var hotspotMode = false

    /** 截断响应的记录次数（只记前几条，别把日志环刷满） */
    private val truncatedLogged = java.util.concurrent.atomic.AtomicInteger()

    /** 是否已记录过「下游设备的 DNS 已接管」，避免同一事件刷满日志 */
    @Volatile
    private var downstreamDnsLogged = false

    /** 底层物理网络 DNS 的缓存（避免每次直通查询都枚举网络） */
    @Volatile
    private var dnsCache: List<InetAddress> = emptyList()

    @Volatile
    private var dnsCacheAt = 0L

    /** 让 OkHttp 创建的 socket 绕过自身 TUN，防止上游流量环路 */
    private class ProtectedSocketFactory(
        private val delegate: SocketFactory,
        private val service: VpnService
    ) : SocketFactory() {
        override fun createSocket(): Socket = delegate.createSocket().also { service.protect(it) }
        override fun createSocket(host: String, port: Int): Socket =
            delegate.createSocket(host, port).also { service.protect(it) }

        override fun createSocket(address: java.net.InetAddress, port: Int): Socket =
            delegate.createSocket(address, port).also { service.protect(it) }

        override fun createSocket(
            address: java.net.InetAddress,
            port: Int,
            localAddress: java.net.InetAddress?,
            localPort: Int
        ): Socket = delegate.createSocket(address, port, localAddress, localPort)
            .also { service.protect(it) }

        override fun createSocket(
            host: String,
            port: Int,
            localAddress: java.net.InetAddress?,
            localPort: Int
        ): Socket = delegate.createSocket(host, port, localAddress, localPort)
            .also { service.protect(it) }
    }

    override fun onCreate() {
        super.onCreate()
        ConfigManager.init(applicationContext)
        PresetManager.init(applicationContext)
        WhitelistManager.init(applicationContext)
        // 主机名型 DoH / DoT 上游的引导解析器：绕过已被自身接管的系统 DNS
        bootstrapper = Bootstrapper(
            socketProtector = SocketProtector { s -> runCatching { protect(s) }.getOrDefault(false) },
            datagramProtector = DatagramProtector { s -> runCatching { protect(s) }.getOrDefault(false) }
        )
        val client = OkHttpClient.Builder()
            // 首次查询要付「bootstrap 解析上游主机名 + TLS 握手」的冷启动成本，
            // 5s 在弱网/首次连接时不够，会把第一条查询打成失败（表现为启动后第一个红点）
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(true)
            .dns(BootstrapDns(bootstrapper!!))
            .socketFactory(ProtectedSocketFactory(SocketFactory.getDefault(), this))
            .build()
        resolver = DnsResolver(
            client = client,
            socketProtector = SocketProtector { s -> runCatching { protect(s) }.getOrDefault(false) },
            datagramProtector = DatagramProtector { s -> runCatching { protect(s) }.getOrDefault(false) },
            bootstrapper = bootstrapper,
            systemDns = SystemDnsChannel(
                serversProvider = { underlyingDnsServers() },
                datagramProtector = DatagramProtector { s -> runCatching { protect(s) }.getOrDefault(false) },
                socketProtector = SocketProtector { s -> runCatching { protect(s) }.getOrDefault(false) },
                onEvent = { msg -> DnsStats.system(msg) }
            )
        )
        tcpDns = TcpDnsServer(
            writeToTun = { pkt -> writePacket(pkt) },
            executor = executor,
            // TCP 链路上不能返回 TC：那等于让客户端"再用 TCP 重试一次"，会卡死
            resolve = { q -> resolver.resolve(q, DnsMessage.questionDomain(q), requireComplete = true) },
            onEvent = { msg -> DnsStats.system(msg) }
        )
    }

    /**
     * 当前物理网络（Wi-Fi / 流量）配置的 DNS 服务器。
     *
     * 非网页域名的直通查询要发到这里——也就是「没装本应用时系统会用的那台 DNS」。
     * 只取非 VPN 传输的网络，避免查到自己；结果缓存 10 秒，网络切换后自动跟上。
     */
    private fun underlyingDnsServers(): List<InetAddress> {
        val now = System.currentTimeMillis()
        if (now - dnsCacheAt < DNS_CACHE_MS) return dnsCache
        val out = ArrayList<InetAddress>()
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching
            // 当前网络排第一位：cm.allNetworks 会把「已断开但还登记着」的网络也列出来，
            // 那些网络的 DNS 是连不通的，排在前面就会让每条查询白等一个超时（4 台 × 1.5s = 6s）
            val ordered = ArrayList<android.net.Network>()
            cm.activeNetwork?.let { ordered += it }
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) if (n != cm.activeNetwork) ordered += n
            // 两轮：先只收「已验证」的（最可信），一台都取不到再放宽。
            // 注意不能在单轮里硬过滤——有 VPN 时底层网络有时会短暂失去 VALIDATED，
            // 那样会把列表清空，直通和兜底一起失效（表现为 0ms 红点、网页全挂）。
            val strict = ArrayList<InetAddress>()
            val loose = ArrayList<InetAddress>()
            for (n in ordered) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                val target =
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) strict else loose
                for (addr in lp.dnsServers) {
                    if (target.none { it == addr }) target.add(addr)
                }
            }
            out.addAll(if (strict.isNotEmpty()) strict else loose)
        }
        val result = out.take(4)
        dnsCache = result
        dnsCacheAt = now
        return result
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand: action=${intent?.action} running=$isRunning")
        when (intent?.action) {
            ACTION_START -> {
                autoRestarts = 0
                DnsStats.system("收到启动指令")
                startVpn()
            }
            ACTION_STOP -> stopVpn()
            else -> {
                // 系统按 START_STICKY 重启服务时 intent 为 null：仅在仍持有授权时自动恢复
                if (!isRunning) {
                    if (autoRestarts < MAX_AUTO_RESTARTS && VpnService.prepare(this) == null) {
                        autoRestarts++
                        DnsStats.system("服务被系统终止后自动恢复（第 $autoRestarts 次）")
                        startVpn()
                    } else {
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun startVpn() {
        if (isRunning) return
        Log.i(TAG, "startVpn: 进入前台服务")
        // 先转前台：startForegroundService() 要求 5 秒内调用 startForeground()，
        // 若把 establish() 放在前面，一旦它耗时过长会被系统判定为前台服务启动异常。
        try {
            startForegroundInternal()
        } catch (e: Exception) {
            Log.e(TAG, "startForeground 失败", e)
            DnsStats.onVpnError("前台服务启动失败：" + (e.message ?: e.javaClass.simpleName))
            runCatching { stopSelf() }
            return
        }
        DnsStats.system("前台服务已就绪")
        hotspotMode = ConfigManager.config.hotspot
        var iface = establishInterface()
        if (iface == null) {
            // 首次启动（刚授权 / 上一次接口尚未完全释放）时 establish() 会返回 null，
            // 用户看到的就是「第一次必然失败，关掉再开才好」。重试一次即可救回绝大多数情况。
            DnsStats.system("建立接口失败，250ms 后重试一次")
            runCatching { Thread.sleep(250) }
            iface = establishInterface()
        }
        Log.i(TAG, "establish 结果：${iface != null}（${iface ?: "null"}）")
        if (iface == null) {
            // 不要静默退出：把原因写进统计层，UI 会显示「启动失败：<原因>」
            DnsStats.onVpnError(
                "建立 VPN 接口失败（已重试一次）：授权可能已被撤销，或设备上已有其他 VPN 正在运行"
            )
            stopVpn()
            return
        }
        tunInterface = iface
        outStream = FileOutputStream(iface.fileDescriptor)
        isRunning = true
        DnsStats.onVpnStart()
        if (hotspotMode) {
            forwarder = DirectForwarder(
                mtu = MTU,
                writeToTun = { pkt -> writePacket(pkt) },
                socketProtector = { sock -> runCatching { protect(sock) }.getOrDefault(false) },
                datagramProtector = { d -> runCatching { protect(d) }.getOrDefault(false) },
                localSourceIp = PacketCodec.ipToInt(ipBytes(TUN_ADDRESS)),
                lookupDomains = { ip -> domainMap.domainsFor(ip) },
                isWebDomain = { d -> WhitelistManager.matches(d) || WebDomain.isWeb(d) },
                onEvent = { msg -> DnsStats.system(msg) }
            )
            DnsStats.system("VPN 接口已建立，接管模式：默认路由 0.0.0.0/0，本机与下游设备流量均进隧道")
            DnsStats.system("旁注：抓进来的包必须由本应用送出，因此所有流量都会经过本应用转发；域名判定决定它用哪条 DNS")
        } else {
            DnsStats.system("VPN 接口已建立，开始接管 DNS（$TUN_ADDRESS/$TUN_PREFIX → $FAKE_DNS）")
        }
        val upstreamCount = underlyingDnsServers().size
        DnsStats.system(
            if (upstreamCount > 0) {
                "网页域名走加密通道；非网页域名（App 接口等）直通底层 DNS（$upstreamCount 台）"
            } else {
                "未获取到底层网络 DNS，非网页域名暂由本应用通道解析"
            }
        )
        logEffectiveConfig()
        Thread({ packetLoop(iface) }, "dns-tun-read").start()
    }

    /** 每次尝试都新建 Builder：Builder 一旦 establish() 过就不能复用 */
    private fun establishInterface(): ParcelFileDescriptor? {
        return try {
            val builder = Builder()
                .setSession("DNSSwitch")
                .addAddress(TUN_ADDRESS, TUN_PREFIX)
                .addDnsServer(FAKE_DNS)
                .addRoute(DNS_SUBNET, TUN_PREFIX)
                .setMtu(MTU)
                // 接管模式：申请默认路由，下游设备的转发流量也会命中 VPN 路由进 TUN。
                // 路由只能按 IP 前缀匹配、表达不了"只抓 53 端口"，所以只能全量接管再在用户态分流。
                .setBlocking(true)
                .setConfigureIntent(
                    PendingIntent.getActivity(
                        this, 0,
                        Intent(this, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                )
            if (hotspotMode) builder.addRoute("0.0.0.0", 0)
            builder.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish 异常", e)
            DnsStats.system("establish 异常：" + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    /**
     * 启动时把「策略 + 实际生效的通道」写进日志。
     * 这一行能直接排除「界面选了 A、实际跑的是 B」这类问题——之前只能靠猜。
     */
    private fun logEffectiveConfig() {
        val cfg = ConfigManager.config
        val ch = ArrayList<String>(3)
        if (cfg.traditional.enabled) {
            val proto = if (cfg.traditional.useTcp) "TCP" else "UDP"
            val addr = cfg.traditional.server.ifEmpty { cfg.traditional.serverV6 }
            ch += "传统 DNS($addr:${cfg.traditional.port} $proto)"
        }
        if (cfg.doh.enabled) ch += "DoH(${cfg.doh.url})"
        if (cfg.dot.enabled) ch += "DoT(${cfg.dot.server}:${cfg.dot.port})"
        DnsStats.system(
            "策略：${cfg.strategy.label}｜" +
                if (ch.isEmpty()) "没有启用任何通道" else "通道：" + ch.joinToString("、")
        )
    }

    private fun startForegroundInternal() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.vpn_notification_title),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, DnsVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 3,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.vpn_notification_title))
            .setContentText(getString(R.string.vpn_notification_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_notification, getString(R.string.vpn_notification_stop), stopIntent)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ 必须显式指定前台服务类型（清单中声明为 specialUse）
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun packetLoop(iface: ParcelFileDescriptor) {
        val inStream = FileInputStream(iface.fileDescriptor)
        val buffer = ByteArray(32767)
        var failures = 0
        var firstFailReason: String? = null
        var giveUp = false

        /** 非瞬时异常的计数与上报：连续 20 次才判定为不可恢复并留痕退出 */
        fun failOnce(reason: String) {
            failures++
            if (firstFailReason == null) {
                firstFailReason = reason
                DnsStats.system("读隧道失败：$reason（自动重试中）")
            }
            if (failures >= 20) {
                DnsStats.onVpnError("读隧道连续失败（已重试 $failures 次）：$reason")
                giveUp = true
            }
        }

        try {
            while (isRunning && !giveUp) {
                val len = try {
                    inStream.read(buffer)
                } catch (e: Exception) {
                    if (!isRunning) break
                    val reason = e.message ?: e.javaClass.simpleName
                    Log.e(TAG, "读隧道异常：$reason")
                    // 个别 ROM 可能无视 setBlocking(true)：EAGAIN 表示“暂无数据”，退避重试而非退出
                    if (reason.contains("EAGAIN", ignoreCase = true) ||
                        reason.contains("Try again", ignoreCase = true)
                    ) {
                        Thread.sleep(50)
                    } else {
                        failOnce(reason)
                        Thread.sleep(200)
                    }
                    continue
                }
                if (len < 0) {
                    failOnce("read() 返回 $len")
                    Thread.sleep(200)
                    continue
                }
                if (len == 0) {
                    // TUN 正常不应返回 0，按瞬时抖动处理
                    Thread.sleep(50)
                    continue
                }
                failures = 0
                firstFailReason = null
                try {
                    dispatch(buffer, len)
                } catch (e: Exception) {
                    // 单个数据包异常不应中断隧道
                }
            }
        } finally {
            Log.e(TAG, "packetLoop 退出：${firstFailReason ?: "服务被停止"}")
            DnsStats.system("隧道读循环退出：${firstFailReason ?: "服务被停止"}")
            stopVpn()
        }
    }

    private fun dispatch(buffer: ByteArray, len: Int) {
        val parsed = PacketParser.parseIpv4(buffer, len) ?: return
        when (parsed.protocol) {
            PacketParser.PROTO_UDP -> {
                if (parsed.dstPort == DNS_PORT) {
                    val query = parsed.dnsPayload
                    if (query.size < 12) return
                    val domain = DnsMessage.questionDomain(query)
                    if (hotspotMode && !downstreamDnsLogged &&
                        PacketCodec.ipToInt(parsed.srcIp) != PacketCodec.ipToInt(ipBytes(TUN_ADDRESS))
                    ) {
                        downstreamDnsLogged = true
                        DnsStats.system("下游设备的 DNS 查询已进入隧道（源 ${ipString(parsed.srcIp)}）")
                    }
                    executor.execute {
                        val upstream = try {
                            resolver.resolve(query, domain)
                        } catch (e: Exception) {
                            null
                        }
                        val response = upstream?.let { DnsMessage.adoptResponse(it, query) }
                            ?: DnsMessage.buildServfail(query)
                        // 接管模式下顺手记下「域名 → 这些 IP」：后续按目的 IP 反查域名要用
                        if (hotspotMode && upstream != null) {
                            val ips = DnsMessage.rdataOfType(upstream, DnsMessage.TYPE_A)
                                .filter { it.size == 4 }
                                .map { DnsMessage.formatIpv4(it) }
                            if (ips.isNotEmpty()) domainMap.record(domain, ips)
                        }
                        // 应答源地址用"查询本来的目的地址"：本机查询的 dst 就是虚拟 DNS 10.111.222.2，
                        // 回包源必须与它一致，否则客户端认不出这是给谁的应答。
                        if (DnsMessage.isTruncated(response) && truncatedLogged.incrementAndGet() <= 5) {
                            DnsStats.system(
                                "上游响应被截断（$domain）：已让客户端改用 TCP 重试——该路径现已可用"
                            )
                        }
                        val packets = ResponseBuilder.buildUdpResponse(parsed, response, parsed.dstIp, MTU)
                        for (p in packets) writePacket(p)
                    }
                }
                // 非 53 端口：接管模式下交给直连转发器；未接管时本就不该有包进来（只路由了 /24）
                forwarder?.handle(parsed)
            }
            PacketParser.PROTO_TCP -> {
                if (parsed.dstPort == DNS_PORT) {
                    // 真的把 TCP DNS 服务起来（而不是回 RST）：
                    // 客户端在响应被截断时会改用 TCP 重试，回 RST 会让那一步必然失败。
                    // 本机与下游设备的 TCP 查询都走同一条解析链路。
                    tcpDns?.handle(parsed)
                    return
                }
                forwarder?.handle(parsed)
            }
        }
    }

    private fun writePacket(packet: ByteArray) {
        synchronized(writeLock) {
            try {
                outStream?.write(packet)
            } catch (e: Exception) {
                // 隧道写入失败意味着服务已不可用，把原因留给 UI，避免静默失效
                if (isRunning) {
                    Log.e(TAG, "writePacket 失败", e)
                    DnsStats.onVpnError("隧道写入失败：" + (e.message ?: e.javaClass.simpleName))
                }
                isRunning = false
            }
        }
    }

    private fun stopVpn() {
        isRunning = false
        runCatching { forwarder?.close() }
        forwarder = null
        hotspotMode = false
        domainMap.clear()
        runCatching { tcpDns?.close() }
        try {
            tunInterface?.close()
        } catch (e: Exception) {
        }
        tunInterface = null
        outStream = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
        DnsStats.onVpnStop()
    }

    override fun onRevoke() {
        // 用户在系统设置中关闭 VPN，或其他 VPN 应用接管
        Log.w(TAG, "onRevoke：系统撤销了 VPN")
        DnsStats.onVpnError("系统撤销了 VPN：可能有其他 VPN 接管，或授权被系统/用户收回")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        isRunning = false
        executor.shutdownNow()
        super.onDestroy()
    }
}
