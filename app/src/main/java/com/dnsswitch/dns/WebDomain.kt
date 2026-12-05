package com.dnsswitch.dns

/**
 * 判断一个域名是否「确定是浏览器访问的网页」。
 *
 * 为什么要分：本应用只该对网站用加密通道解析。各 App 的接口 / 推送 / 统计域名
 * （`api.xxx.com`、`hm.baidu.com`、`log.xxx.net` 这类）交给底层网络的 DNS，
 * 才能保证它们的行为和没装本应用时一致。
 *
 * 判定规则（保守优先，宁可漏判也不误判）：
 * 1. `www.` 开头 → 一定是对外的站点首页；
 * 2. 「裸注册域名 + 常见门户后缀」，如 `bilibili.com`、`taobao.com.cn`；
 * 3. 其它带子域名的（`api.`、`m.`、`hm.`、`log.` 等）一律按 App 内部域名处理。
 *
 * 注意：不用"后缀是 .com 就算网页"这种规则——那会把 `api.douyin.com` 也判成网页，
 * 等于完全没有过滤效果。
 */
object WebDomain {

    /** 单级常见后缀 */
    private val SINGLE_SUFFIXES = setOf(
        "com", "cn", "net", "org", "info", "biz", "top", "site",
        "xyz", "online", "shop", "vip", "club", "cc", "tv", "io", "co", "me"
    )

    /** 两级后缀（需要整体作为一个后缀匹配，否则 `com.cn` 会被拆错） */
    private val TWO_LEVEL_SUFFIXES = setOf(
        "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
        "co.uk", "co.jp", "com.hk", "com.tw"
    )

    fun isWeb(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty()) return false
        if (h.startsWith("www.")) return true

        val labels = h.split('.')
        if (labels.size < 2) return false
        if (labels.any { it.isEmpty() }) return false

        val twoLevel = if (labels.size >= 3) labels.takeLast(2).joinToString(".") else null
        val knownTwoLevel = twoLevel != null && twoLevel in TWO_LEVEL_SUFFIXES
        val suffixLen = if (knownTwoLevel) 2 else 1

        // 必须恰好是「注册域名 + 后缀」，多一级子域名就当作 App 域名
        if (labels.size != suffixLen + 1) return false

        return if (knownTwoLevel) twoLevel in TWO_LEVEL_SUFFIXES
        else labels.last() in SINGLE_SUFFIXES
    }
}
