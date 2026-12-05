package com.dnsswitch.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolvedDomainMapTest {

    @Test
    fun record_thenLookup_returnsDomain() {
        val m = ResolvedDomainMap()
        m.record("www.bilibili.com", listOf("1.2.3.4"), ttlSeconds = 60, now = 1_000L)
        assertEquals(listOf("www.bilibili.com"), m.domainsFor("1.2.3.4", now = 2_000L))
    }

    @Test
    fun domainIsNormalized_lowercaseAndTrailingDot() {
        val m = ResolvedDomainMap()
        m.record("  WWW.BiliBili.com.  ", listOf("1.2.3.4"), now = 0L)
        assertEquals(listOf("www.bilibili.com"), m.domainsFor("1.2.3.4", now = 0L))
    }

    @Test
    fun expiredEntry_returnsNothing() {
        val m = ResolvedDomainMap()
        // ttl 会被夹到最小 30 秒
        m.record("a.com", listOf("9.9.9.9"), ttlSeconds = 1, now = 0L)
        assertEquals(emptyList<String>(), m.domainsFor("9.9.9.9", now = 31_000L))
        assertEquals(0, m.size())
    }

    @Test
    fun severalDomainsOnOneIp_allReturned() {
        val m = ResolvedDomainMap()
        m.record("www.a.com", listOf("5.5.5.5"), now = 0L)
        m.record("api.b.com", listOf("5.5.5.5"), now = 0L)
        val got = m.domainsFor("5.5.5.5", now = 0L).toSet()
        assertEquals(setOf("www.a.com", "api.b.com"), got)
    }

    @Test
    fun sameDomainRecordedTwice_doesNotDuplicate() {
        val m = ResolvedDomainMap()
        m.record("x.com", listOf("7.7.7.7"), now = 0L)
        m.record("x.com", listOf("7.7.7.7"), now = 1_000L)
        assertEquals(listOf("x.com"), m.domainsFor("7.7.7.7", now = 2_000L))
        assertEquals(1, m.size())
    }

    @Test
    fun blankDomainOrEmptyIps_ignored() {
        val m = ResolvedDomainMap()
        m.record("", listOf("1.1.1.1"))
        m.record("a.com", emptyList())
        assertEquals(0, m.size())
        assertTrue(m.domainsFor("1.1.1.1").isEmpty())
    }

    @Test
    fun sweepDropsEverythingExpired() {
        val m = ResolvedDomainMap()
        m.record("a.com", listOf("1.1.1.1"), ttlSeconds = 60, now = 0L)
        assertEquals(1, m.size())
        m.sweep(now = 120_000L)
        assertEquals(0, m.size())
    }

    @Test
    fun clearEmptiesMap() {
        val m = ResolvedDomainMap()
        m.record("a.com", listOf("1.1.1.1"))
        m.record("b.com", listOf("2.2.2.2"))
        m.clear()
        assertEquals(0, m.size())
        assertTrue(m.domainsFor("1.1.1.1").isEmpty())
    }

    @Test
    fun perIpDomainCountIsCapped() {
        val m = ResolvedDomainMap()
        for (i in 0 until 20) m.record("d$i.com", listOf("3.3.3.3"), now = 0L)
        val got = m.domainsFor("3.3.3.3", now = 0L)
        assertTrue("单 IP 域名数应被限制，实际 ${got.size}", got.size <= 8)
        // 保留的是最近几条，最早的应已被挤掉
        assertTrue(got.none { it == "d0.com" })
    }
}
