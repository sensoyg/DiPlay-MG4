package com.shilapi.xcertplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mg4EnhancementsTest {
    @Test
    fun launcherOverlayResolvesDbi68AndSwi69Packages() {
        val dbi68 = Mg4LauncherOverlaySupport.profileForVersion("DBI68-29558-1X00RXX-20250530")
        assertNotNull(dbi68)
        assertEquals("com.saicmotor.hmi.launcher", dbi68!!.launcherPackage)

        val swi69 = Mg4LauncherOverlaySupport.profileForVersion("SWI69-29958-1300R45")
        assertNotNull(swi69)
        assertEquals("com.saicmotor.launcher", swi69!!.launcherPackage)

        assertNull(Mg4LauncherOverlaySupport.profileForVersion("UNKNOWN-BUILD"))

        val scaled = dbi68.scaledFor(960, 360)
        assertEquals(663, scaled.x)
        assertEquals(44, scaled.y)
        assertEquals(205, scaled.width)
        assertEquals(149, scaled.height)
    }

    @Test
    fun nightModePreferenceFollowsHeadlightsThenSystem() {
        assertTrue(resolveNightMode(NightModePreference.AUTO, systemDark = false, sideLightsOn = true))
        assertFalse(resolveNightMode(NightModePreference.AUTO, systemDark = true, sideLightsOn = false))
        assertTrue(resolveNightMode(NightModePreference.AUTO, systemDark = true, sideLightsOn = null))
        assertFalse(resolveNightMode(NightModePreference.AUTO, systemDark = false, sideLightsOn = null))

        assertTrue(resolveNightMode(NightModePreference.SYSTEM, systemDark = true, sideLightsOn = false))
        assertFalse(resolveNightMode(NightModePreference.SYSTEM, systemDark = false, sideLightsOn = true))

        assertTrue(resolveNightMode(NightModePreference.DARK, systemDark = false, sideLightsOn = false))
        assertFalse(resolveNightMode(NightModePreference.LIGHT, systemDark = true, sideLightsOn = true))
    }

    @Test
    fun callMonitorReturnsToCarPlayDuringAndAfterCallAndRecoversMusic() {
        val self = "com.shihab.diplay.hudtest"
        val logic = Mg4CallMonitorLogic(selfPackage = self)

        // CarPlay is in foreground playing music before call.
        var step = logic.step(
            nowMs = 1_000L,
            callActive = false,
            musicActive = true,
            carPlayForeground = true,
            topPackage = self,
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
        )
        assertFalse(step.bringCarPlayToFront)
        assertFalse(step.recoverAudioAfterCall)

        // Call arrives and car's BT dialer steals focus.
        step = logic.step(
            nowMs = 2_000L,
            callActive = true,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.saicmotor.hmi.btphone",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
        )
        assertFalse(step.bringCarPlayToFront)

        // After grace delay while dialer stays on top, pull CarPlay back to front.
        step = logic.step(
            nowMs = 3_000L,
            callActive = true,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.saicmotor.hmi.btphone",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
        )
        assertTrue(step.bringCarPlayToFront)
        assertFalse(step.recoverAudioAfterCall)

        // Call ends while dialer or launcher is still visible -> recover audio & return to CarPlay.
        step = logic.step(
            nowMs = 10_000L,
            callActive = false,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.saicmotor.hmi.launcher",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
        )
        assertTrue(step.recoverAudioAfterCall)
        assertTrue(step.wasMusicPlayingBeforeCall)
        assertTrue(step.bringCarPlayToFront)
    }

    @Test
    fun callMonitorDoesNotHijackNonPhoneAppsOrDisabledSettings() {
        val self = "com.shihab.diplay.hudtest"
        val logic = Mg4CallMonitorLogic(selfPackage = self)

        logic.step(
            nowMs = 1_000L,
            callActive = false,
            musicActive = false,
            carPlayForeground = true,
            topPackage = self,
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = false,
        )
        logic.step(
            nowMs = 2_000L,
            callActive = true,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.saicmotor.hmi.btphone",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = false,
        )
        // User manually switched to MG4Control during call -> do not override.
        var step = logic.step(
            nowMs = 4_000L,
            callActive = true,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.mg4.control",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = false,
        )
        assertFalse(step.bringCarPlayToFront)

        // Call ends while user is still on MG4Control -> do not pull back and respect disabled recovery.
        step = logic.step(
            nowMs = 6_000L,
            callActive = false,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.mg4.control",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = false,
        )
        assertFalse(step.bringCarPlayToFront)
        assertFalse(step.recoverAudioAfterCall)
    }

    @Test
    fun callMonitorReturnsToCarPlayWhenSaicPhoneStealsFocusWithoutAudioMode() {
        val self = "com.shihab.diplay"
        val logic = Mg4CallMonitorLogic(selfPackage = self)

        logic.step(
            nowMs = 1_000L,
            callActive = false,
            musicActive = false,
            carPlayForeground = true,
            topPackage = self,
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
        )

        var step = logic.step(
            nowMs = 2_000L,
            callActive = false,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.saicmotor.hmi.phone",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
        )
        assertFalse(step.bringCarPlayToFront)

        step = logic.step(
            nowMs = 2_700L,
            callActive = false,
            musicActive = false,
            carPlayForeground = false,
            topPackage = "com.saicmotor.hmi.phone",
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
        )
        assertTrue(step.bringCarPlayToFront)
        assertTrue(Mg4CallMonitorLogic.isCarPhonePackage("com.saicmotor.hmi.phone"))
        assertFalse(Mg4CallMonitorLogic.isCarPhonePackage("com.saicmotor.hmi.launcher"))
    }

    @Test
    fun callMonitorSendsCarPlayHomeOnceWhenCallConnects() {
        val self = "com.shihab.diplay"
        val logic = Mg4CallMonitorLogic(selfPackage = self)

        // Incoming ring: callActive=true, callConnected=false -> must not send Home yet.
        var step = logic.step(
            nowMs = 1_000L,
            callActive = true,
            musicActive = false,
            carPlayForeground = true,
            topPackage = self,
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
            callConnected = false,
            dashboardOnCallEnabled = true,
        )
        assertFalse(step.sendCarPlayHome)

        // Call answered: callConnected=true -> wait 1.2s before sending Home.
        step = logic.step(
            nowMs = 2_000L,
            callActive = true,
            musicActive = false,
            carPlayForeground = true,
            topPackage = self,
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
            callConnected = true,
            dashboardOnCallEnabled = true,
        )
        assertFalse(step.sendCarPlayHome)

        step = logic.step(
            nowMs = 3_300L,
            callActive = true,
            musicActive = false,
            carPlayForeground = true,
            topPackage = self,
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
            callConnected = true,
            dashboardOnCallEnabled = true,
        )
        assertTrue(step.sendCarPlayHome)

        // Subsequent polls during the same call must not send Home again.
        step = logic.step(
            nowMs = 5_000L,
            callActive = true,
            musicActive = false,
            carPlayForeground = true,
            topPackage = self,
            autoReturnEnabled = true,
            autoAudioRecoveryEnabled = true,
            callConnected = true,
            dashboardOnCallEnabled = true,
        )
        assertFalse(step.sendCarPlayHome)
    }

    @Test
    fun mg4ClusterOverlayPlacementMatchesDbi68Display1() {
        val place = Mg4ClusterOverlay.placement(800, 480)
        assertEquals(Mg4ClusterOverlay.Placement(x = 482, y = 126, side = 260), place)

        val config = Mg4ClusterOverlay.streamConfig()
        assertEquals(400, config.widthPixels)
        assertEquals(400, config.heightPixels)
        assertEquals("maps:/car/instrumentcluster", config.initialUrl)
    }

    @Test
    fun mg4ClusterToggleLogicTogglesOnlyOnLongPressInClusterMode() {
        val logic = Mg4ClusterToggleLogic()
        assertFalse(logic.userHidden)

        // Short press on center button (301) must not toggle map visibility.
        assertFalse(logic.onHardkey(301, isDown = true, isLongPress = false, swcMode = 1, currentTab = 1, nowMs = 1_000L))
        assertFalse(logic.userHidden)

        // Up/Down keys (297/298) must not toggle map visibility.
        assertFalse(logic.onHardkey(298, isDown = true, isLongPress = true, swcMode = 1, currentTab = 1, nowMs = 1_500L))
        assertFalse(logic.userHidden)

        // Media mode (0) must not toggle cluster map.
        assertFalse(logic.onHardkey(301, isDown = true, isLongPress = true, swcMode = 0, currentTab = 1, nowMs = 2_000L))
        assertFalse(logic.userHidden)

        // Long press on center button (301) in Window/Cluster mode (1) on Navigation tab (1) hides map.
        assertTrue(logic.onHardkey(301, isDown = true, isLongPress = true, swcMode = 1, currentTab = 1, nowMs = 3_000L))
        assertTrue(logic.userHidden)

        // Cooldown prevents duplicate longpress events from immediately flipping back.
        assertFalse(logic.onHardkey(301, isDown = true, isLongPress = true, swcMode = 1, currentTab = 1, nowMs = 3_200L))
        assertTrue(logic.userHidden)

        // Another long press after cooldown brings map back.
        assertTrue(logic.onHardkey(301, isDown = true, isLongPress = true, swcMode = 1, currentTab = 1, nowMs = 5_000L))
        assertFalse(logic.userHidden)
    }

    @Test
    fun mg4ClusterOverlayFormatsEtaAndDistance() {
        assertNull(Mg4ClusterOverlay.formatEtaText(null, nowWallMs = 1_000_000L))
        val formatted = Mg4ClusterOverlay.formatEtaText(
            com.shilapi.xcertplay.hud.CarPlayRouteSummary(
                remainingSeconds = 600L,
                remainingMeters = 12_400L,
            ),
            nowWallMs = 1_700_000_000_000L,
        )
        assertEquals("10 dk · 12 km", formatted)
        val hours = Mg4ClusterOverlay.formatEtaText(
            com.shilapi.xcertplay.hud.CarPlayRouteSummary(
                remainingSeconds = 5_100L,
                remainingMeters = 84_000L,
            ),
            nowWallMs = 1_700_000_000_000L,
        )
        assertEquals("1 sa 25 dk · 84 km", hours)
    }

    @Test
    fun topEdgeHvacGestureTriggersOnTopTapAndSwipeDown() {
        val g = TopEdgeHvacGesture(
            tapZonePx = 20f,
            swipeZonePx = 44f,
            swipeDistancePx = 36f,
            tapSlopPx = 16f,
        )
        // Tap in very top strip (y = 10) -> consumed on DOWN, triggers on UP.
        assertEquals(
            TopEdgeHvacGesture.Result.CONSUME,
            g.onTouch(android.view.MotionEvent.ACTION_DOWN, 1, 200f, 10f),
        )
        assertEquals(
            TopEdgeHvacGesture.Result.TRIGGER_HVAC,
            g.onTouch(android.view.MotionEvent.ACTION_UP, 1, 202f, 12f),
        )

        // Tap between tapZone..swipeZone (y = 35) -> passes through to CarPlay!
        assertEquals(
            TopEdgeHvacGesture.Result.PASS_THROUGH,
            g.onTouch(android.view.MotionEvent.ACTION_DOWN, 1, 200f, 35f),
        )
        assertEquals(
            TopEdgeHvacGesture.Result.PASS_THROUGH,
            g.onTouch(android.view.MotionEvent.ACTION_UP, 1, 200f, 35f),
        )

        // Swipe down starting at y = 35 -> passes through on DOWN, triggers on MOVE >= 36px down.
        assertEquals(
            TopEdgeHvacGesture.Result.PASS_THROUGH,
            g.onTouch(android.view.MotionEvent.ACTION_DOWN, 1, 200f, 35f),
        )
        assertEquals(
            TopEdgeHvacGesture.Result.TRIGGER_HVAC,
            g.onTouch(android.view.MotionEvent.ACTION_MOVE, 1, 204f, 75f),
        )
        assertEquals(
            TopEdgeHvacGesture.Result.CONSUME,
            g.onTouch(android.view.MotionEvent.ACTION_UP, 1, 204f, 75f),
        )

        // Multi-finger gesture resets and passes through (3-finger swipe for DiPlay settings).
        assertEquals(
            TopEdgeHvacGesture.Result.CONSUME,
            g.onTouch(android.view.MotionEvent.ACTION_DOWN, 1, 200f, 10f),
        )
        assertEquals(
            TopEdgeHvacGesture.Result.PASS_THROUGH,
            g.onTouch(android.view.MotionEvent.ACTION_POINTER_DOWN, 2, 220f, 15f),
        )
    }

    @Test
    fun mg4ControlBridgeConstantsMatchExternalApi() {
        assertEquals("com.mg4.control.action.EXECUTE", Mg4ControlBridge.ACTION_EXECUTE)
        assertEquals("action", Mg4ControlBridge.EXTRA_ACTION)
        assertEquals("HVAC_POPUP", Mg4ControlBridge.ACTION_HVAC_POPUP)
        assertEquals(listOf("com.mg4.control", "com.mg4.control.offline"), Mg4ControlBridge.PACKAGES)
    }
}
