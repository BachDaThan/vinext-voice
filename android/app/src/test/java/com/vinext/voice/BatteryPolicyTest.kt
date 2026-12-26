package com.vinext.voice

import com.vinext.voice.BatteryPolicy.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** The battery's temperature. Charge and battery saver: OmegaStreamingTest. */
class BatteryPolicyTest {

    private fun tier(mode: EngineMode, hot: Boolean) =
        BatteryPolicy.choose(mode, batteryPct = 80, powerSave = false, hot = hot)

    @Test
    fun turboStopsAt39Degrees() {
        assertFalse(HeatGuard().isHot(250))
        assertFalse(HeatGuard().isHot(389))
        assertTrue(HeatGuard().isHot(390))
        assertTrue(HeatGuard().isHot(455))
        assertEquals(Tier.VIZIPVOICE, tier(EngineMode.AUTO, HeatGuard().isHot(389)))
        assertEquals(Tier.PIPER, tier(EngineMode.AUTO, HeatGuard().isHot(390)))
    }

    @Test
    fun turboComesBackOnlyWhenItHasReallyCooledDown() {
        val guard = HeatGuard()
        val answers = listOf(380, 389, 390, 389, 380, 370, 369, 380, 389, 391).map(guard::isHot)
        assertEquals(listOf(false, false, true, true, true, true, false, false, false, true), answers)
    }

    @Test
    fun aGearTheUserChoseStays() {
        assertEquals(Tier.VIZIPVOICE, tier(EngineMode.FORCE_VIZIPVOICE, hot = true))
        assertEquals(Tier.PIPER, tier(EngineMode.FORCE_PIPER, hot = false))
        assertEquals(Tier.PIPER, tier(EngineMode.BATTERY_SAVER, hot = false))
        assertTrue(EngineMode.BATTERY_SAVER.adaptive)
        assertFalse(EngineMode.FORCE_VIZIPVOICE.adaptive)
    }

    @Test
    fun noSensorOrNonsenseChangesNothing() {
        for (value in listOf(null, Int.MIN_VALUE, Int.MAX_VALUE, -999, 9999)) {
            assertFalse("$value", HeatGuard().isHot(value))
            val hot = HeatGuard().apply { isHot(400) }
            assertTrue("$value", hot.isHot(value))
        }
    }

    /** A night of reading, a sentence every 5 s, the battery around 39 °C. */
    @Test
    fun aWarmNightDoesNotFlipBetweenEngines() {
        val random = Random(1)
        val night = List(8 * 720) { (388 + 8 * sin(2 * PI * it / 720) + random.nextDouble(-4.0, 4.0)).roundToInt() }
        fun changes(hot: (Int) -> Boolean) = night.map(hot).zipWithNext().count { (a, b) -> a != b }
        val guard = HeatGuard()
        val mean = ArrayDeque<Int>()
        val single = changes { it >= BatteryPolicy.HOT_TENTHS }
        val averaged = changes { mean.addLast(it); if (mean.size > 12) mean.removeFirst(); mean.average() >= BatteryPolicy.HOT_TENTHS }
        val two = changes(guard::isHot)
        println("engine changes in 8 h: one threshold $single, one-minute mean $averaged, two thresholds $two")
        assertTrue("$two", two <= 1)
        assertTrue("$single", single > 100)
    }
}
