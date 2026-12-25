package com.loopsai.chat

import com.loopsai.analytics.AnalyticsCollectorConfig
import com.loopsai.analytics.AutoTracker
import com.loopsai.analytics.LoopsAIAnalyticsOptions
import com.loopsai.chat.internal.LoopsAnalyticsCoordinator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LoopsAnalyticsCoordinatorTest {

    @Before
    fun resetAutoTracker() {
        AutoTracker.autoTrackTouches = false
        AutoTracker.autoTrackScreens = true
    }

    private fun config(options: LoopsAIAnalyticsOptions? = null) = LoopsAIChatConfig(
        agentId = "agent-1",
        analytics = LoopsAnalyticsConfig(loopsAIAnalytics = options),
    )

    private fun remote(json: String): AnalyticsCollectorConfig? =
        AnalyticsCollectorConfig.parse(JSONObject(json))

    @Test
    fun `fails closed when remote is null and host did not enable`() {
        assertFalse(LoopsAnalyticsCoordinator.enabledOf(config(), null))
    }

    @Test
    fun `remote enabled flag drives the decision`() {
        val enabled = remote("""{"enabled": true}""")
        val disabled = remote("""{"enabled": false}""")
        assertTrue(LoopsAnalyticsCoordinator.enabledOf(config(), enabled))
        assertFalse(LoopsAnalyticsCoordinator.enabledOf(config(), disabled))
    }

    @Test
    fun `host enabled override wins over remote`() {
        val enabled = remote("""{"enabled": false}""")
        assertTrue(LoopsAnalyticsCoordinator.enabledOf(config(LoopsAIAnalyticsOptions(enabled = true)), enabled))
        assertTrue(LoopsAnalyticsCoordinator.enabledOf(config(LoopsAIAnalyticsOptions(enabled = true)), null))
        val remoteEnabled = remote("""{"enabled": true}""")
        assertFalse(LoopsAnalyticsCoordinator.enabledOf(config(LoopsAIAnalyticsOptions(enabled = false)), remoteEnabled))
    }

    @Test
    fun `autoTrackTouches defaults to opt-in false`() {
        assertFalse(LoopsAnalyticsCoordinator.autoTrackTouchesOf(config(), null))
        assertTrue(LoopsAnalyticsCoordinator.autoTrackScreensOf(config(), null))
        assertFalse(AutoTracker.autoTrackTouches)
        assertTrue(AutoTracker.autoTrackScreens)
    }

    @Test
    fun `remote auto_track_touches true enables touch tracking`() {
        val r = remote("""{"enabled": true, "auto_track_touches": true}""")
        assertTrue(LoopsAnalyticsCoordinator.autoTrackTouchesOf(config(), r))
        val rOff = remote("""{"enabled": true, "auto_track_touches": false}""")
        assertFalse(LoopsAnalyticsCoordinator.autoTrackTouchesOf(config(), rOff))
    }

    @Test
    fun `host autoTrackTouches false beats remote true`() {
        val r = remote("""{"enabled": true, "auto_track_touches": true}""")
        assertFalse(
            LoopsAnalyticsCoordinator.autoTrackTouchesOf(
                config(LoopsAIAnalyticsOptions(autoTrackTouches = false)), r))
    }

    @Test
    fun `remote auto_track_screens false disables screen tracking`() {
        val r = remote("""{"enabled": true, "auto_track_screens": false}""")
        assertFalse(LoopsAnalyticsCoordinator.autoTrackScreensOf(config(), r))
    }

    @Test
    fun `collector config parse exposes auto track fields`() {
        val cfg = remote(
            """{"enabled": true, "auto_track_screens": false, "auto_track_touches": true}""")!!
        assertEquals(false, cfg.autoTrackScreens)
        assertEquals(true, cfg.autoTrackTouches)
    }
}
