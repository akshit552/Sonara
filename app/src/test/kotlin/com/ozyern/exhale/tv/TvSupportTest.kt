package com.ozyern.exhale.tv

import com.ozyern.exhale.constants.LowEndTvPreference
import com.ozyern.exhale.constants.TvModePreference
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvSupportTest {

    @Test
    fun resolveTvModeHonorsPreferenceAndHardware() {
        assertTrue(resolveTvMode(TvModePreference.AUTO, hardwareTv = true))
        assertFalse(resolveTvMode(TvModePreference.AUTO, hardwareTv = false))
        assertTrue(resolveTvMode(TvModePreference.ON, hardwareTv = false))
        assertFalse(resolveTvMode(TvModePreference.OFF, hardwareTv = true))
    }

    @Test
    fun resolveLowEndTvModeAppliesOnlyWhenTvOrForced() {
        assertTrue(resolveLowEndTvMode(LowEndTvPreference.AUTO, tvActive = true, hardwareLowEnd = true))
        assertFalse(resolveLowEndTvMode(LowEndTvPreference.AUTO, tvActive = true, hardwareLowEnd = false))
        assertFalse(resolveLowEndTvMode(LowEndTvPreference.AUTO, tvActive = false, hardwareLowEnd = true))
        assertTrue(resolveLowEndTvMode(LowEndTvPreference.ON, tvActive = false, hardwareLowEnd = false))
        assertFalse(resolveLowEndTvMode(LowEndTvPreference.OFF, tvActive = true, hardwareLowEnd = true))
    }
}
