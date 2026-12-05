package com.dnsswitch.dns

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebDomain：哪些域名算「确定是浏览器网页」 */
class WebDomainTest {

    @Test
    fun wwwPrefixIsWeb() {
        assertTrue(WebDomain.isWeb("www.baidu.com"))
        assertTrue(WebDomain.isWeb("www.bilibili.com"))
        assertTrue(WebDomain.isWeb("www.example.com.cn"))
    }

    @Test
    fun barePortalDomainIsWeb() {
        assertTrue(WebDomain.isWeb("bilibili.com"))
        assertTrue(WebDomain.isWeb("taobao.com.cn"))
        assertTrue(WebDomain.isWeb("example.org"))
        assertTrue(WebDomain.isWeb("foo.top"))
    }

    @Test
    fun appApiSubdomainIsNotWeb() {
        // 这些是 App 的接口 / 统计 / 推送域名，必须走系统 DNS
        assertFalse(WebDomain.isWeb("api.douyin.com"))
        assertFalse(WebDomain.isWeb("hm.baidu.com"))
        assertFalse(WebDomain.isWeb("api5.biliapi.net"))
        assertFalse(WebDomain.isWeb("api.foo.com.cn"))
        assertFalse(WebDomain.isWeb("log.example.org"))
    }

    @Test
    fun caseAndTrailingDotAreNormalized() {
        assertTrue(WebDomain.isWeb("WWW.Baidu.COM"))
        assertTrue(WebDomain.isWeb("bilibili.com."))
        assertFalse(WebDomain.isWeb("API.Douyin.Com"))
    }

    @Test
    fun unknownSuffixIsNotWeb() {
        // 后缀不在常见门户列表里 → 不认定是网页（保守优先）
        assertFalse(WebDomain.isWeb("example.local"))
        assertFalse(WebDomain.isWeb("printer.lan"))
    }

    @Test
    fun invalidInputIsNotWeb() {
        assertFalse(WebDomain.isWeb(""))
        assertFalse(WebDomain.isWeb("   "))
        assertFalse(WebDomain.isWeb("localhost"))
        assertFalse(WebDomain.isWeb("com"))
        assertFalse(WebDomain.isWeb("a..b.com"))
    }
}
