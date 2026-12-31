package app.readly.tts.pocket

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PokkaCpuTest {
    private fun detect(mask: String, capacities: Map<Int, Int>, runtime: Int): PokkaCpu {
        val read: (String) -> String = { path ->
            if (path == "/proc/thread-self/status") {
                "Name:\treadly-tts\nCpus_allowed:\t$mask\nCpus_allowed_list:\t0\n"
            } else {
                val id = path.substringBeforeLast('/').substringAfterLast("/cpu").toInt()
                check(path == "/sys/devices/system/cpu/cpu$id/cpu_capacity")
                capacities.getValue(id).toString() + "\n"
            }
        }
        return PokkaCpu.detect(runtime, read) { source, error ->
            throw AssertionError("Unexpected fallback for $source", error)
        }
    }

    private fun PokkaCpu.workers(limit: Int = 0) =
        PokkaPerformance(maxWorkers = limit).workers(available, equivalentCores)

    @Test
    fun foregroundAndBackgroundMasksMatchThePixelBudget() {
        val cores = listOf(627, 627, 800, 800, 800, 800, 1024).withIndex().associate { it.index to it.value }
        val foreground = detect("0000007f", cores, 7)
        val background = detect("0000003f", cores, 7)
        assertEquals(PokkaCpu(7, 5), foreground)
        assertEquals(PokkaCpu(6, 5), background)
        assertEquals(5, background.workers())
        assertEquals(5, background.workers(8))
        assertEquals(2, background.workers(2))
    }

    @Test
    fun eightCoresCanHaveDifferentBudgetsAndLargerDevicesCanUseMore() {
        val equal = (0..11).associateWith { 1024 }
        val mixed = (0..7).associateWith { if (it < 6) 512 else 1024 }
        assertEquals(7, detect("ff", equal, 8).workers())
        assertEquals(5, detect("ff", mixed, 8).workers())
        assertEquals(11, detect("fff", equal, 12).workers())
        assertEquals(2, detect("ff", equal, 3).workers())
        assertEquals(1, detect("10", emptyMap(), 8).workers())
        assertEquals(64, PokkaPerformance().workers(128))
    }

    @Test
    fun nonContiguousAffinityReadsOnlyAllowedCpuIds() {
        val cores = mapOf(1 to 700, 7 to 700, 33 to 800)
        assertEquals(PokkaCpu(3, 2), detect("00000002,00000082", cores, 8))
    }

    @Test
    fun missingDetailsReportWhichLimitWasUsedAndKeepTheKnownAffinity() {
        for (bad in listOf("", "Cpus_allowed: 0", "Cpus_allowed: malformed")) {
            val notices = mutableListOf<String>()
            val cpu = PokkaCpu.detect(4, { bad }) { source, _ -> notices.add(source) }
            assertEquals(listOf("affinity"), notices)
            assertEquals(3, cpu.workers())
        }
        for (error in listOf(IOException("unavailable"), SecurityException("denied"))) {
            var reports = 0
            val cpu = PokkaCpu.detect(8, { path ->
                if (path.endsWith("status")) "Cpus_allowed: 0f" else throw error
            }) { source, cause ->
                assertEquals("capacity", source)
                assertSame(error, cause)
                reports++
            }
            assertEquals(1, reports)
            assertEquals(3, cpu.workers())
        }
    }
}
