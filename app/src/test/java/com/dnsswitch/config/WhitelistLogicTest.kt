package com.dnsswitch.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WhitelistLogic：输入归一化、子域名匹配、增删 */
class WhitelistLogicTest {

    @Test
    fun normalize_stripsSchemePathPortWildcard() {
        assertEquals("www.example.com", WhitelistLogic.normalize("https://www.example.com/a/b?x=1"))
        assertEquals("example.com", WhitelistLogic.normalize("example.com:8443"))
        assertEquals("example.com", WhitelistLogic.normalize("*.example.com"))
        assertEquals("example.com", WhitelistLogic.normalize("Example.COM."))
        assertEquals("example.com", WhitelistLogic.normalize("  example.com  "))
    }

    @Test
    fun normalize_rejectsNonDomain() {
        assertNull(WhitelistLogic.normalize(""))
        assertNull(WhitelistLogic.normalize("   "))
        assertNull(WhitelistLogic.normalize("localhost"))
        assertNull(WhitelistLogic.normalize("a..b.com"))
        assertNull(WhitelistLogic.normalize("bad host.com"))
        assertNull(WhitelistLogic.normalize("http://"))
    }

    @Test
    fun matches_exactAndSubdomain() {
        val entries = listOf("bilibili.com")
        assertTrue(WhitelistLogic.matches("bilibili.com", entries))
        assertTrue(WhitelistLogic.matches("m.bilibili.com", entries))
        assertTrue(WhitelistLogic.matches("a.b.bilibili.com", entries))
        assertTrue(WhitelistLogic.matches("WWW.BiliBili.com", entries))
    }

    @Test
    fun matches_doesNotMatchLookalikes() {
        val entries = listOf("bilibili.com")
        // 前缀拼凑与后缀伪装都不能命中
        assertFalse(WhitelistLogic.matches("notbilibili.com", entries))
        assertFalse(WhitelistLogic.matches("bilibili.com.evil.cn", entries))
    }

    @Test
    fun matches_emptyListNeverMatches() {
        assertFalse(WhitelistLogic.matches("www.example.com", emptyList()))
        assertFalse(WhitelistLogic.matches("", listOf("example.com")))
    }

    @Test
    fun add_normalizesDeduplicatesAndRejectsInvalid() {
        val list = mutableListOf<String>()
        assertEquals("a.com", WhitelistLogic.add(list, "https://a.com/x"))
        assertEquals(listOf("a.com"), list)

        // 重复添加（大小写 / 协议不同）不应产生第二条
        WhitelistLogic.add(list, "A.com")
        WhitelistLogic.add(list, "http://a.com/")
        assertEquals(1, list.size)

        assertNull(WhitelistLogic.add(list, "localhost"))
        assertEquals(1, list.size)
    }
}
