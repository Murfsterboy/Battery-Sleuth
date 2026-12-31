package com.batterysleuth

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

/** Overnight top-up and "Travelling tomorrow", against the stand-in Home Assistant. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TopUpTest {
    private lateinit var server: FakeHomeAssistant

    private fun at(dayOffset: Int, hour: Int, minute: Int = 0): Long = Calendar.getInstance().apply {
        set(2027, Calendar.JANUARY, 15, hour, minute, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, dayOffset)
    }.timeInMillis

    @Before fun setUp() {
        Db.resetForTests()
        TopUp.tryPause = 0
        server = FakeHomeAssistant()
        server.plugState = "on"
        Settings(ctx).apply {
            limitOn = true
            limit = 80
            haUrl = "http://127.0.0.1:${server.port}"
            haToken = "secret-token"
            haEntity = "switch.charger"
            smartOvernight = true
            resumeOn = true
            resumeLevel = 30
        }
    }

    @After fun tearDown() {
        server.stop()
        Db.resetForTests()
    }

    private fun battery(level: Int, plugged: Boolean, t: Long) = ChargeControl.onBattery(ctx, level, plugged, t)
    private fun offs() = server.calls.count { it.contains("turn_off") }
    private fun ons() = server.calls.count { it.contains("turn_on") }

    /** Charged to 80% at 23:00 with no alarm, and the plug switched off. */
    private fun chargedByEleven() {
        battery(60, true, at(0, 22, 30))
        battery(80, true, at(0, 23))
        battery(80, false, at(0, 23, 1))
        assertEquals(1, offs())
    }

    @Test fun topsUpAfterDroppingTenPercent() {
        chargedByEleven()
        battery(71, false, at(1, 4))
        assertEquals("not yet", 0, ons())
        battery(70, false, at(1, 5))
        assertEquals(1, ons())
        battery(70, true, at(1, 5, 1))
        assertTrue(notifications().any { it.title() == "Topping up from 70%" })
        TopUp.confirm(ctx, true, at(1, 5, 2))
        assertEquals("stays on", 1, offs())
        battery(80, true, at(1, 5, 15))
        assertEquals(2, offs())
        // And again if it drops again.
        battery(80, false, at(1, 5, 16))
        battery(70, false, at(1, 9, 30))
        assertEquals(2, ons())
    }

    @Test fun switchesOffAgainIfThePhoneIsNotOnTheCharger() {
        chargedByEleven()
        battery(70, false, at(1, 2))
        assertEquals(1, ons())
        battery(69, false, at(1, 2, 1))
        assertEquals(1, ons())
        TopUp.confirm(ctx, false, at(1, 2, 2))
        assertEquals(2, offs())
        assertEquals("off", server.plugState)
        battery(68, false, at(1, 2, 10))
        assertEquals("waits half an hour", 1, ons())
        battery(67, false, at(1, 2, 31))
        assertEquals(2, ons())
    }

    @Test fun looksAgainAfterNinetySeconds() {
        chargedByEleven()
        battery(70, false, at(1, 2))
        battery(70, false, at(1, 2, 1))
        assertEquals("still waiting for power", 1, offs())
        battery(70, false, at(1, 2) + 90_000)
        assertEquals(2, offs())
        assertTrue(ChargeLog.text(ctx).contains("No power reached the phone"))
    }

    @Test fun recoversIfTheCheckNeverRan() {
        chargedByEleven()
        battery(70, false, at(1, 2))
        battery(69, false, at(1, 2, 20))
        assertEquals(2, offs())
        assertEquals(1, ons())
    }

    @Test fun daytimeKeepsTheUsualLowLevel() {
        chargedByEleven()
        battery(65, false, at(1, 11))
        assertEquals(0, ons())
        battery(30, false, at(1, 17))
        assertEquals(1, ons())
    }

    @Test fun offMeansOff() {
        Settings(ctx).topUpOn = false
        chargedByEleven()
        battery(60, false, at(1, 4))
        assertEquals(0, ons())
    }

    @Test fun leavesAPlugAloneThatItDidNotSwitchOff() {
        battery(60, true, at(0, 22))
        battery(65, false, at(0, 22, 10))   // taken off the charger before the limit
        battery(50, false, at(1, 2))
        assertEquals(0, ons())
    }

    @Test fun anAlarmStillTimesTheCharge() {
        chargedByEleven()
        val pi = PendingIntent.getActivity(ctx, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        ctx.getSystemService(AlarmManager::class.java)
            .setAlarmClock(AlarmManager.AlarmClockInfo(at(1, 7), pi), pi)
        battery(70, false, at(1, 2))
        battery(70, true, at(1, 2, 1))
        assertTrue(SmartCharge.isWaiting(ctx))
        assertEquals(2, offs())
        SmartCharge.start(ctx, SmartCharge.startAt(ctx), "time")
        assertEquals("on", server.plugState)
    }

    /** The night of 30 December: Home Assistant couldn't be reached while the phone slept. */
    @Test fun keepsTryingWhenHomeAssistantCannotBeReached() {
        chargedByEleven()
        val good = Settings(ctx).haUrl
        Settings(ctx).haUrl = "http://127.0.0.1:1"
        battery(70, false, at(1, 2))
        assertEquals(0, ons())
        assertTrue(notifications().any { it.title() == "Couldn't top up at 70%" })
        assertTrue(ChargeLog.text(ctx), ChargeLog.text(ctx).contains("Home Assistant not reached"))
        Settings(ctx).haUrl = good
        battery(70, false, at(1, 2, 15))   // the next wake-up, at the same level
        assertEquals(1, ons())
    }

    @Test fun wakesItselfThroughTheNight() {
        assertEquals(at(1, 2, 15), TopUp.nextCheck(ctx, at(1, 2)))
        assertEquals("daytime: when the night starts", at(1, 21), TopUp.nextCheck(ctx, at(1, 14)))
        Settings(ctx).topUpOn = false
        assertEquals(null, TopUp.nextCheck(ctx, at(1, 2)))
    }

    @Test fun logSkipsRepeats() {
        ChargeLog.add(ctx, at(0, 22), "first")
        ChargeLog.add(ctx, at(0, 23), "same")
        ChargeLog.add(ctx, at(1, 0), "same")
        assertEquals(2, ChargeLog.text(ctx).lines().size)
        assertTrue(ChargeLog.text(ctx).lines()[0].endsWith("23:00  same"))
    }

    @Test fun travelEndsAtNoonOnTheDay() {
        assertEquals(at(1, 12), Travel.endsAt(at(0, 21)))
        assertEquals(at(1, 12), Travel.endsAt(at(0, 9)))
        assertEquals(at(1, 12), Travel.endsAt(at(1, 1)))   // tapped after midnight
        val s = Settings(ctx)
        s.travelUntil = at(1, 12)
        assertEquals(89, s.stopAt(at(1, 11)))
        assertEquals(80, s.stopAt(at(1, 12)))
        s.limit = 90
        assertEquals(90, s.stopAt(at(1, 11)))
    }

    @Test fun travelChargesHigherAndTopsUp() {
        chargedByEleven()
        Travel.start(ctx, at(0, 23, 5))
        assertEquals("switches on straight away", 1, ons())
        battery(80, true, at(0, 23, 6))
        battery(88, true, at(0, 23, 14))
        assertEquals(1, offs())
        battery(89, true, at(0, 23, 15))
        assertEquals(2, offs())
        battery(89, false, at(0, 23, 16))
        battery(79, false, at(1, 5))
        assertEquals(2, ons())
    }

    @Test fun travelWhileAlreadyChargingAndCancelling() {
        battery(60, true, at(0, 22))
        Travel.start(ctx, at(0, 22, 5))
        battery(82, true, at(0, 22, 30))
        assertEquals(0, offs())
        Travel.stop(ctx)
        assertFalse(Settings(ctx).travelling(at(0, 22, 31)))
        battery(82, true, at(0, 22, 32))
        assertEquals(1, offs())
    }

    @Test fun travelReplansAChargeWaitingForTheAlarm() {
        val pi = PendingIntent.getActivity(ctx, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
        ctx.getSystemService(AlarmManager::class.java)
            .setAlarmClock(AlarmManager.AlarmClockInfo(at(1, 7), pi), pi)
        battery(60, true, at(0, 22))
        val before = SmartCharge.startAt(ctx)
        battery(60, false, at(0, 22, 1))
        Travel.start(ctx, at(0, 22, 5))
        assertFalse(SmartCharge.isWaiting(ctx))
        battery(60, true, at(0, 22, 6))
        assertTrue(SmartCharge.isWaiting(ctx))
        assertTrue("starts earlier to reach 89%", SmartCharge.startAt(ctx) < before)
    }
}
