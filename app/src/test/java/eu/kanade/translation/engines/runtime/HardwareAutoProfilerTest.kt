package eu.kanade.translation.engines.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class HardwareAutoProfilerTest {

    @Test
    fun `detectTier selects NPU_W8A8 when NPU is supported and libraries are ready`() {
        val tier = HardwareAutoProfiler.detectTier(
            npuSupported = true,
            npuLibrariesReady = true,
            totalRamBytes = 8L * 1024L * 1024L * 1024L,
        )
        assertEquals(HardwareAutoProfiler.HardwareTier.NPU_W8A8, tier)
    }

    @Test
    fun `detectTier selects MID_GPU_CPU when NPU is absent and RAM is sufficient`() {
        val tier = HardwareAutoProfiler.detectTier(
            npuSupported = false,
            npuLibrariesReady = false,
            totalRamBytes = 8L * 1024L * 1024L * 1024L,
        )
        assertEquals(HardwareAutoProfiler.HardwareTier.MID_GPU_CPU, tier)
    }

    @Test
    fun `detectTier selects LOW_RAM_CPU on low-memory devices without NPU`() {
        val tier = HardwareAutoProfiler.detectTier(
            npuSupported = false,
            npuLibrariesReady = false,
            totalRamBytes = 4L * 1024L * 1024L * 1024L,
        )
        assertEquals(HardwareAutoProfiler.HardwareTier.LOW_RAM_CPU, tier)
    }
}
