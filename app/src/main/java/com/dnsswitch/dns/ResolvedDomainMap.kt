package com.dnsswitch.dns

/**
 * 域名 → IPv4 的短期映射，用来回答「这条流量的目的 IP 是哪个域名」。
 *
 * 为什么需要它：TUN 里只有 IP 包，**看不到域名**（也看不到是哪个 App 发的包）。
 * 但这些域名本来就是我们自己解析的——回答查询时把 A 记录顺手记下来，
 * 后续按目的 IP 反查即可。于是「按域名决定怎么处理」在流量层才有可能落地。
 *
 * 只作为判断线索使用，**不作为 DNS 缓存**：
 * 客户端有自己的 TTL 与缓存策略，这里给一个保守的固定有效期即可，
 * 过期只会让判定退化成「未知」（按 App 流量处理），不会返回错误答案。
 *
 * 同一 IP 可能对应多个域名（CDN 共用回源地址），所以一个 IP 保留一组域名；
 * 判定时由调用方决定「只要有一个网页域名就算网页」还是别的策略。
 */
class ResolvedDomainMap(
    /** 条目上限，超过就清理过期项；仍超则整体清空（宁可丢线索，也不要无限涨内存） */
    private val maxEntries: Int = 4096
) {

    private class Entry(val domain: String, val expireAt: Long)

    private val lock = Any()
    private val byIp = HashMap<String, MutableList<Entry>>()
    private var entries = 0

    /** 记录一次解析结果。ttlSeconds 会被夹在 [30, 3600] 秒内。 */
    fun record(
        domain: String,
        ips: Collection<String>,
        ttlSeconds: Long = DEFAULT_TTL_SECONDS,
        now: Long = System.currentTimeMillis()
    ) {
        val d = domain.trim().lowercase().trimEnd('.')
        if (d.isEmpty() || ips.isEmpty()) return
        val ttl = ttlSeconds.coerceIn(30L, 3600L) * 1000
        val expireAt = now + ttl
        synchronized(lock) {
            for (ip in ips) {
                val key = ip.trim()
                if (key.isEmpty()) continue
                val list = byIp.getOrPut(key) { ArrayList(2) }
                // 同域名重复解析：刷新有效期即可，不再追加
                val existing = list.firstOrNull { it.domain == d }
                if (existing != null) {
                    list.remove(existing)
                    entries--
                }
                list.add(Entry(d, expireAt))
                entries++
                if (list.size > MAX_DOMAINS_PER_IP) {
                    // 只保留最新的若干条，避免一个 CDN 地址无限堆域名
                    val drop = list.size - MAX_DOMAINS_PER_IP
                    repeat(drop) { list.removeAt(0) }
                    entries -= drop
                }
            }
            if (entries > maxEntries) {
                sweepLocked(now)
                if (entries > maxEntries) {
                    byIp.clear()
                    entries = 0
                }
            }
        }
    }

    /** 反查某 IP 当前已知的域名（可能为空，表示「不知道这是谁」） */
    fun domainsFor(ip: String, now: Long = System.currentTimeMillis()): List<String> {
        synchronized(lock) {
            val list = byIp[ip.trim()] ?: return emptyList()
            if (list.isEmpty()) return emptyList()
            val alive = ArrayList<String>(list.size)
            val it = list.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.expireAt <= now) {
                    it.remove()
                    entries--
                } else {
                    alive.add(e.domain)
                }
            }
            if (list.isEmpty()) byIp.remove(ip.trim())
            return alive
        }
    }

    fun sweep(now: Long = System.currentTimeMillis()) {
        synchronized(lock) { sweepLocked(now) }
    }

    fun size(): Int = synchronized(lock) { entries }

    fun clear() {
        synchronized(lock) {
            byIp.clear()
            entries = 0
        }
    }

    private fun sweepLocked(now: Long) {
        val it = byIp.entries.iterator()
        while (it.hasNext()) {
            val list = it.next().value
            val li = list.iterator()
            while (li.hasNext()) {
                if (li.next().expireAt <= now) {
                    li.remove()
                    entries--
                }
            }
            if (list.isEmpty()) it.remove()
        }
    }

    private companion object {
        const val DEFAULT_TTL_SECONDS = 300L
        const val MAX_DOMAINS_PER_IP = 8
    }
}
