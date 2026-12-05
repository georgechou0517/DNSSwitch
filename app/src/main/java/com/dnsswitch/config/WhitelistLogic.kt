package com.dnsswitch.config

/**
 * 域名白名单的纯逻辑：归一化、匹配、增删。
 *
 * 语义：**名单内的域名一定走加密通道**，且默认覆盖其子域名——填 `bilibili.com`
 * 就等于覆盖 `www.bilibili.com`、`m.bilibili.com` 等。不在名单里的域名仍按
 * [com.dnsswitch.dns.WebDomain] 的启发式规则自动判断。
 *
 * 不依赖 Android，便于单测。
 */
object WhitelistLogic {

    /**
     * 把用户输入归一化成裸域名。
     *
     * 允许用户直接粘贴 `https://www.example.com/path?x=1`、`example.com:8080`、`*.example.com`，
     * 统一收敛成 `www.example.com` / `example.com` / `example.com`。
     * 明显不是域名（空串、单段 "localhost"、含非法字符）返回 null。
     */
    fun normalize(raw: String): String? {
        var s = raw.trim().lowercase()
        if (s.isEmpty()) return null

        // 去掉协议头
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        // 去掉路径 / 查询 / 片段
        val cut = s.indexOfAny(charArrayOf('/', '?', '#'))
        if (cut >= 0) s = s.substring(0, cut)
        // 去掉端口（域名里不含冒号）
        val colon = s.indexOf(':')
        if (colon >= 0) s = s.substring(0, colon)
        // 去掉通配符与前导/末尾的点
        s = s.trim().removePrefix("*.").trimStart('.').trimEnd('.')
        if (s.isEmpty() || s.length > 253) return null
        if (!s.all { it.isLetterOrDigit() || it == '-' || it == '.' }) return null

        val labels = s.split('.')
        if (labels.size < 2) return null
        if (labels.any { it.isEmpty() }) return null
        return s
    }

    /** 精确匹配或子域名匹配（`m.bilibili.com` 命中条目 `bilibili.com`） */
    fun matches(domain: String, entries: Collection<String>): Boolean {
        if (entries.isEmpty()) return false
        val d = domain.trim().trimEnd('.').lowercase()
        if (d.isEmpty()) return false
        for (e in entries) {
            if (d == e) return true
            if (d.endsWith(".$e")) return true
        }
        return false
    }

    /** 归一化后追加到 [target]；非法返回 null，已存在则原样返回该域名 */
    fun add(target: MutableList<String>, raw: String): String? {
        val d = normalize(raw) ?: return null
        if (!target.contains(d)) target.add(d)
        return d
    }
}
