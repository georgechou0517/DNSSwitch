package com.dnsswitch.config

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BurnInConfig：默认值、兼容旧配置、未知模式降级、随 AppConfig 往返 */
class BurnInConfigTest {

    @Test
    fun default_isDisabledWithNoMode() {
        val c = BurnInConfig.DEFAULT
        assertFalse(c.enabled)
        assertEquals(BurnInMode.NONE, c.mode)
        assertTrue(c.clockSeconds)
        assertTrue(c.clock24h)
    }

    @Test
    fun parse_missingObjectFallsBackToDefault() {
        assertEquals(BurnInConfig.DEFAULT, BurnInConfig.parse(null))
    }

    @Test
    fun parse_unknownModeDegradesToNone() {
        val c = BurnInConfig.parse(
            JSONObject().put("enabled", true).put("mode", "aurora")
        )
        assertTrue(c.enabled)
        assertEquals(BurnInMode.NONE, c.mode)
    }

    @Test
    fun parse_clockOptions() {
        val c = BurnInConfig.parse(
            JSONObject()
                .put("enabled", true)
                .put("mode", "clock")
                .put("seconds", false)
                .put("h24", false)
        )
        assertEquals(BurnInMode.CLOCK, c.mode)
        assertFalse(c.clockSeconds)
        assertFalse(c.clock24h)
    }

    @Test
    fun appConfig_roundTripKeepsBurnIn() {
        val json = AppConfig.DEFAULT.toJson()
            .put("burnIn", JSONObject().put("enabled", true).put("mode", "oled"))
        val parsed = AppConfig.parse(json)!!
        assertTrue(parsed.burnIn.enabled)
        assertEquals(BurnInMode.OLED, parsed.burnIn.mode)
    }

    @Test
    fun legacyConfigWithRemovedHotspotKeyStillParses() {
        // 旧版本存过 hotspot 字段（透明代理已移除），解析时应当直接忽略而不是报错
        val json = AppConfig.DEFAULT.toJson().put("hotspot", true)
        val parsed = AppConfig.parse(json)
        assertTrue("含已废弃字段的旧配置仍应可解析", parsed != null)
    }

    @Test
    fun oldConfigWithoutBurnInStillParses() {
        val o = JSONObject()
            .put("traditional", TraditionalConfig.DEFAULT.toJson())
            .put("doh", DohConfig.DEFAULT.toJson())
            .put("dot", DotConfig.DEFAULT.toJson())
            .put("strategy", "smart_failover")
        val parsed = AppConfig.parse(o)!!
        assertFalse(parsed.burnIn.enabled)
        assertEquals(BurnInMode.NONE, parsed.burnIn.mode)
    }
}
