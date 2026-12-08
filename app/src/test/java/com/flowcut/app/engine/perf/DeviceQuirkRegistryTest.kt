package com.flowcut.app.engine.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceQuirkRegistryTest {

    @Test
    fun helioG80Android12_flagsSingleVpuOperatingRateSwPipMb16And1080pCap() {
        val quirks = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "Xiaomi",
                brand = "Redmi",
                hardware = "mt6769t",
                board = "lancelot",
                socModel = "MT6769V/CT",
                glRenderer = "Mali-G52 MC2",
                sdk = 31
            )
        )

        assertTrue(quirks.isSingleVpuChipset)
        assertTrue(quirks.disableOperatingRateKey)
        assertTrue(quirks.preferSoftwarePipDecode)
        assertTrue(quirks.requireMacroblock16Alignment)
        assertEquals(1080, quirks.maxSafeExportHeight)
    }

    @Test
    fun unisocT700MotoE40_flagsAllSingleVpuAndStabilityQuirks() {
        val quirks = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "motorola",
                brand = "motorola",
                hardware = "ums512_1h10",
                board = "cyprus",
                socModel = "T700",
                glRenderer = "Mali-G52 3EE MC2",
                sdk = 30
            )
        )

        assertTrue(quirks.isSingleVpuChipset)
        assertTrue(quirks.disableOperatingRateKey)
        assertTrue(quirks.preferSoftwarePipDecode)
        assertTrue(quirks.requireMacroblock16Alignment)
        assertEquals(1080, quirks.maxSafeExportHeight)
    }

    @Test
    fun mediatekMt6833Dimensity700_flagsSingleVpuMb16And1440pCapWithoutDisablingModernOperatingRate() {
        val quirks = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "Xiaomi",
                brand = "Redmi",
                hardware = "mt6833",
                board = "camellia",
                socModel = "MT6833",
                glRenderer = "Mali-G57 MC2",
                sdk = 33
            )
        )

        assertTrue(quirks.isSingleVpuChipset)
        assertFalse(quirks.disableOperatingRateKey)
        assertFalse(quirks.preferSoftwarePipDecode)
        assertTrue(quirks.requireMacroblock16Alignment)
        assertEquals(1440, quirks.maxSafeExportHeight)
    }

    @Test
    fun snapdragonLowEnd680Android12_flagsSingleVpuMb16And1080pCap() {
        val quirks = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "Xiaomi",
                brand = "Redmi",
                hardware = "qcom",
                board = "khaje",
                socModel = "SM6225",
                glRenderer = "Adreno (TM) 610",
                sdk = 31
            )
        )

        assertTrue(quirks.isSingleVpuChipset)
        assertFalse(quirks.disableOperatingRateKey)
        assertTrue(quirks.preferSoftwarePipDecode)
        assertTrue(quirks.requireMacroblock16Alignment)
        assertEquals(1080, quirks.maxSafeExportHeight)
    }

    @Test
    fun flagshipSnapdragon8Gen3_hasNoRestrictiveQuirks() {
        val quirks = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "Samsung",
                brand = "samsung",
                hardware = "qcom",
                board = "pineapple",
                socModel = "SM8650",
                glRenderer = "Adreno (TM) 750",
                sdk = 35
            )
        )

        assertFalse(quirks.isSingleVpuChipset)
        assertFalse(quirks.disableOperatingRateKey)
        assertFalse(quirks.preferSoftwarePipDecode)
        assertFalse(quirks.requireMacroblock16Alignment)
        assertNull(quirks.maxSafeExportHeight)
    }

    @Test
    fun transsionOemOnSingleVpu_disablesOperatingRateKeyEvenOnApi33() {
        val quirks = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                manufacturer = "TECNO",
                brand = "TECNO",
                hardware = "mt6789",
                board = "mt6789",
                socModel = "Helio G99",
                glRenderer = "Mali-G57 MC2",
                sdk = 33
            )
        )

        assertTrue(quirks.isSingleVpuChipset)
        assertTrue(quirks.disableOperatingRateKey)
        assertTrue(quirks.requireMacroblock16Alignment)
        assertEquals(1080, quirks.maxSafeExportHeight)
    }

    @Test
    fun glRendererFallbackDetectsPowerVrWhenSocFieldsAreBlank() {
        val quirks = DeviceQuirkRegistry.evaluate(
            DeviceHardwareIdentity(
                glRenderer = "PowerVR Rogue GE8320",
                sdk = 31
            )
        )

        assertTrue(quirks.isSingleVpuChipset)
        assertTrue(quirks.preferSoftwarePipDecode)
        assertTrue(quirks.requireMacroblock16Alignment)
        assertEquals(1080, quirks.maxSafeExportHeight)
    }

    @Test
    fun emptyHardwareIdentityReturnsNone() {
        assertEquals(DeviceQuirks.NONE, DeviceQuirkRegistry.evaluate(DeviceHardwareIdentity()))
    }
}
