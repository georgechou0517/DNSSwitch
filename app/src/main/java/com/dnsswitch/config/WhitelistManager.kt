package com.dnsswitch.config

import android.content.Context
import org.json.JSONArray

/**
 * 域名白名单的持久化与查询。
 *
 * 与 [ConfigManager] 分开存放：白名单增删很频繁（日志页随手勾选），
 * 不该触发整份运行配置的校验与重写。
 *
 * 查询在 DNS 解析线程上高频调用，所以内存里保持一份不可变 List，
 * 每次修改整体替换（copy-on-write），读侧无需加锁。
 */
object WhitelistManager {

    private const val PREFS = "dnsswitch_whitelist"
    private const val KEY_JSON = "whitelist_json"

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    @Volatile
    private var entries: List<String> = emptyList()

    @Synchronized
    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            entries = parseQuietly(prefs!!.getString(KEY_JSON, null))
        }
    }

    fun all(): List<String> = entries

    /** 该域名是否在白名单内（含子域名匹配） */
    fun matches(domain: String): Boolean = WhitelistLogic.matches(domain, entries)

    fun toJsonArray(): JSONArray = JSONArray().apply { entries.forEach { put(it) } }

    /** @return false 表示输入不是合法域名 */
    @Synchronized
    fun add(raw: String): Boolean {
        val next = entries.toMutableList()
        WhitelistLogic.add(next, raw) ?: return false
        if (next.size != entries.size) {
            entries = next
            persist()
        }
        return true
    }

    @Synchronized
    fun remove(raw: String): Boolean {
        val d = WhitelistLogic.normalize(raw) ?: raw.trim().lowercase()
        if (!entries.contains(d)) return false
        entries = entries.filterNot { it == d }
        persist()
        return true
    }

    private fun persist() {
        prefs?.edit()?.putString(KEY_JSON, toJsonArray().toString())?.apply()
    }

    private fun parseQuietly(s: String?): List<String> {
        if (s.isNullOrEmpty()) return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                WhitelistLogic.normalize(arr.optString(i))?.let { if (!out.contains(it)) out.add(it) }
            }
            out
        }.getOrDefault(emptyList())
    }
}
