package com.dnsswitch.dns

import com.dnsswitch.config.AppConfig
import com.dnsswitch.config.ConfigManager
import com.dnsswitch.config.Strategy
import com.dnsswitch.config.WhitelistManager
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * DNS 解析调度器：按用户配置的策略把查询分发给各通道。
 *
 * 策略：
 * - ALL_TRADITIONAL / ALL_DOH / ALL_DOT：全部走单条通道；
 * - SMART_FAILOVER（默认）：按优先级 DoH → DoT → 传统 DNS 依次尝试，失败自动切换；
 * - PARALLEL_RACE：查询同时发往所有已启用通道，取最快响应（延迟最低）。
 *
 * 关键点：多条通道可同时启用并同时参与工作，不是二选一。
 */
class DnsResolver(
    private val client: OkHttpClient,
    private val socketProtector: SocketProtector = NO_OP_SOCKET_PROTECTOR,
    private val datagramProtector: DatagramProtector = NO_OP_DATAGRAM_PROTECTOR,
    private val bootstrapper: Bootstrapper? = null,
    private val ioExecutor: ExecutorService = Executors.newCachedThreadPool(),
    /** 非网页域名的直通通道（底层物理网络的 DNS） */
    private val systemDns: SystemDnsChannel? = null
) {

    /**
     * @param requireComplete true 时丢弃带 TC 位的响应（只用于 TCP 链路：
     *   "请改用 TCP" 这个信号在 TCP 上没有意义，传下去会让客户端卡死）
     */
    fun resolve(query: ByteArray, domain: String, requireComplete: Boolean = false): ByteArray? {
        // 判定顺序：白名单命中 → 一定走加密通道；否则看域名形态是否像网页；
        // 两者都不是（App 的接口 / 推送 / 统计域名）才交给底层网络 DNS，
        // 目的是不改写 App 原本的解析结果。
        val proxyIt = WhitelistManager.matches(domain) || WebDomain.isWeb(domain)
        if (!proxyIt) {
            val passthrough = systemDns
            // 熔断中或根本没有底层 DNS 时直接跳过：既不该让每条查询白等，也不该记成一次失败
            // （以前会在日志里刷出一排 0ms 的红点，看着像 DNS 坏了，其实是主动跳过）
            if (passthrough != null && !passthrough.isCoolingDown() && passthrough.hasServers()) {
                val t0 = System.currentTimeMillis()
                val r = try {
                    passthrough.query(query)
                } catch (e: Exception) {
                    null
                }
                val ms = System.currentTimeMillis() - t0
                if (r != null && r.size >= 12) {
                    DnsStats.recordPassthrough(domain, ms, true)
                    return r
                }
                DnsStats.recordPassthrough(domain, ms, false)
                // 底层 DNS 不可用（无网络 / 受限）时继续走自己的通道，至少别让 App 直接解析失败
            }
        }

        val cfg = ConfigManager.config
        val channels = buildChannels(cfg)
        if (channels.isEmpty()) {
            // 典型场景：选了「只走 DoT」却没启用 DoT。只报「全部通道失败」会让人以为是网络问题
            if (emptyChannelLogged.incrementAndGet() <= 3) {
                DnsStats.system("所选策略『${cfg.strategy.label}』没有可用通道（对应通道未启用或配置无效）")
            }
            DnsStats.recordServfail(domain, 0)
            return null
        }
        val result = if (cfg.strategy == Strategy.PARALLEL_RACE) {
            race(channels, query, domain, requireComplete)
        } else {
            failover(channels, query, domain, requireComplete)
        }
        if (result != null) return result

        // 兜底：加密通道全失败时改用底层网络 DNS。
        // 宁可这一次没加密，也不要让浏览器整页打不开（配置填错时尤其致命）。
        if (proxyIt) {
            val fallback = systemDns ?: return null
            val t0 = System.currentTimeMillis()
            val fb = try {
                // 最后一搏：绕过熔断、只试一台（这里已经没有别的路可走了）
                fallback.query(query, timeoutMs = 800L, force = true)
            } catch (e: Exception) {
                null
            }
            if (fb != null && fb.size >= 12 && !(requireComplete && DnsMessage.isTruncated(fb))) {
                if (fallbackLogged.incrementAndGet() <= 3) {
                    DnsStats.system("加密通道全部失败，已临时改用系统 DNS（本次查询未加密）")
                }
                DnsStats.recordPassthrough(domain, System.currentTimeMillis() - t0, true)
                return fb
            }
        }
        return null
    }

    private val emptyChannelLogged = java.util.concurrent.atomic.AtomicInteger()
    private val fallbackLogged = java.util.concurrent.atomic.AtomicInteger()
    private val servfailLogged = java.util.concurrent.atomic.AtomicInteger()

    /** 通道优先级：DoH → DoT → 传统 DNS（对应规格"优先走 DoH，失败回退传统 DNS"） */
    private fun buildChannels(cfg: AppConfig): List<DnsChannel> {
        return when (cfg.strategy) {
            Strategy.ALL_TRADITIONAL -> listOfNotNull(channelOf(ChannelType.TRADITIONAL, cfg))
            Strategy.ALL_DOH -> listOfNotNull(channelOf(ChannelType.DOH, cfg))
            Strategy.ALL_DOT -> listOfNotNull(channelOf(ChannelType.DOT, cfg))
            else -> listOfNotNull(
                channelOf(ChannelType.DOH, cfg),
                channelOf(ChannelType.DOT, cfg),
                channelOf(ChannelType.TRADITIONAL, cfg)
            )
        }
    }

    private fun channelOf(type: ChannelType, cfg: AppConfig): DnsChannel? = when (type) {
        ChannelType.TRADITIONAL -> cfg.traditional.takeIf { it.enabled }
            ?.let { TraditionalDnsChannel(it, socketProtector, datagramProtector) }
        ChannelType.DOH -> cfg.doh.takeIf { it.enabled }?.let { DohChannel(it, client) }
        ChannelType.DOT -> cfg.dot.takeIf { it.enabled }
            ?.let { DotChannel(it, socketProtector, bootstrapper) }
    }

    private fun failover(
        channels: List<DnsChannel>,
        query: ByteArray,
        domain: String,
        requireComplete: Boolean
    ): ByteArray? {
        var truncated: ByteArray? = null
        val why = ArrayList<String>(channels.size)
        for (ch in channels) {
            val t0 = System.currentTimeMillis()
            val r = try {
                ch.query(query, ch.defaultTimeoutMs)
            } catch (e: Exception) {
                null
            }
            val ms = System.currentTimeMillis() - t0
            if (r != null && r.size >= 12 && DnsMessage.isTruncated(r)) {
                // 截断的答案不算成功：换下一条通道；实在没有完整的再退回去
                if (truncated == null) truncated = r
                DnsStats.recordQuery(ch.type, domain, ms, false)
                continue
            }
            if (r != null && r.size >= 12) {
                DnsStats.recordQuery(ch.type, domain, ms, true)
                return r
            }
            DnsStats.recordQuery(ch.type, domain, ms, false)
            why += ch.type.label + "：" + (ch.lastError ?: "无应答")
        }
        if (!requireComplete && truncated != null) return truncated
        // 只报前几条：这条能把"哪条通道因为什么失败"一次说清，避免一句"全部通道失败"没法定位
        if (servfailLogged.incrementAndGet() <= 8) {
            DnsStats.system("全部通道失败：$domain（${why.joinToString("；")}）")
        }
        DnsStats.recordServfail(domain, 0)
        return null
    }

    private fun race(
        channels: List<DnsChannel>,
        query: ByteArray,
        domain: String,
        requireComplete: Boolean
    ): ByteArray? {
        val result = AtomicReference<ByteArray?>(null)
        val latch = CountDownLatch(1)
        val t0 = System.currentTimeMillis()
        for (ch in channels) {
            ioExecutor.execute {
                val s = System.currentTimeMillis()
                val r = try {
                    ch.query(query, ch.defaultTimeoutMs)
                } catch (e: Exception) {
                    null
                }
                val ms = System.currentTimeMillis() - s
                val ok = r != null && r.size >= 12 &&
                    !(requireComplete && DnsMessage.isTruncated(r))
                DnsStats.recordQuery(ch.type, domain, ms, ok)
                if (ok && result.compareAndSet(null, r)) latch.countDown()
            }
        }
        val overall = channels.maxOf { it.defaultTimeoutMs } + 500
        latch.await(overall, TimeUnit.MILLISECONDS)
        val r = result.get()
        if (r == null) DnsStats.recordServfail(domain, System.currentTimeMillis() - t0)
        return r
    }

    /** 单通道测试：example.com A 记录 */
    fun test(type: ChannelType): String {
        val cfg = ConfigManager.config
        val ch = channelOf(type, cfg)
            ?: return json(false, "通道未启用或配置无效", 0, null)
        val q = DnsMessage.buildQuery("example.com", DnsMessage.TYPE_A)
        val t0 = System.currentTimeMillis()
        val r = try {
            ch.query(q, ch.defaultTimeoutMs)
        } catch (e: Exception) {
            null
        }
        val ms = System.currentTimeMillis() - t0
        if (r == null || r.size < 12) return json(false, "查询失败或超时", ms, null)
        val rcode = r[3].toInt() and 0x0F
        if (rcode != 0) return json(true, "服务器返回 RCODE=$rcode", ms, null)
        return json(true, null, ms, DnsMessage.firstAnswerIpv4(r))
    }

    private fun json(ok: Boolean, error: String?, ms: Long, ip: String?): String {
        val o = JSONObject()
        o.put("ok", ok)
        o.put("ms", ms)
        if (error != null) o.put("error", error)
        if (ip != null) o.put("ip", ip)
        return o.toString()
    }

    companion object {
        /** 未启动 VPN 时的通道测试（无 TUN，无需 protect） */
        fun testChannel(type: ChannelType): String {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
            return DnsResolver(client).test(type)
        }
    }
}
