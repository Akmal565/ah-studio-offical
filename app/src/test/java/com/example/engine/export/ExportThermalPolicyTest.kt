package com.example.engine.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the export thermal policy: the device being hot may slow *background* work and add a tiny
 * render-loop yield, but must NEVER change what the export produces, and on a cool device the
 * pipeline must run at exactly full speed (no yield, prefetch on).
 */
class ExportThermalPolicyTest {

  @Test
  fun nominalDeviceRunsAtFullSpeed() {
    assertFalse(ExportThermalPolicy.isThrottling(ThermalStatus.NONE))
    assertFalse(ExportThermalPolicy.isThrottling(ThermalStatus.LIGHT))
    assertTrue(ExportThermalPolicy.prefetchAllowed(ThermalStatus.NONE))
    assertEquals(0L, ExportThermalPolicy.renderLoopYieldMs(ThermalStatus.NONE))
  }

  @Test
  fun moderateThrottlingOnlyReports() {
    assertTrue(ExportThermalPolicy.isThrottling(ThermalStatus.MODERATE))
    // Still no yield and prefetch keeps running below SEVERE: the export stays fast.
    assertTrue(ExportThermalPolicy.prefetchAllowed(ThermalStatus.MODERATE))
    assertEquals(0L, ExportThermalPolicy.renderLoopYieldMs(ThermalStatus.MODERATE))
  }

  @Test
  fun severeThrottlingShedsBackgroundPrefetchOnly() {
    assertTrue(ExportThermalPolicy.isThrottling(ThermalStatus.SEVERE))
    assertFalse(ExportThermalPolicy.prefetchAllowed(ThermalStatus.SEVERE))
    assertEquals(0L, ExportThermalPolicy.renderLoopYieldMs(ThermalStatus.SEVERE))
  }

  @Test
  fun criticalThrottlingAddsTheSmallRenderLoopYield() {
    assertTrue(ExportThermalPolicy.isThrottling(ThermalStatus.CRITICAL))
    assertFalse(ExportThermalPolicy.prefetchAllowed(ThermalStatus.CRITICAL))
    assertEquals(2L, ExportThermalPolicy.renderLoopYieldMs(ThermalStatus.CRITICAL))
    assertEquals(2L, ExportThermalPolicy.renderLoopYieldMs(ThermalStatus.EMERGENCY))
    assertEquals(2L, ExportThermalPolicy.renderLoopYieldMs(ThermalStatus.SHUTDOWN))
  }

  @Test
  fun statusLabelsAreStable() {
    assertEquals("nominal", ThermalStatus.describe(ThermalStatus.NONE))
    assertEquals("moderate", ThermalStatus.describe(ThermalStatus.MODERATE))
    assertEquals("severe", ThermalStatus.describe(ThermalStatus.SEVERE))
    assertEquals("critical", ThermalStatus.describe(ThermalStatus.CRITICAL))
    // Unknown values must not crash the panel.
    assertTrue(ThermalStatus.describe(99).startsWith("unknown"))
  }
}
