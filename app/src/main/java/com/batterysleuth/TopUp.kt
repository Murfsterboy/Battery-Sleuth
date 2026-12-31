package com.batterysleuth

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Overnight top-up: while the phone has no power at night, charge again once the battery is a set
 * amount below the limit, so it isn't low in the morning when there's no alarm to time it to.
 *
 * An unplugged phone lying still goes into deep sleep (Doze): battery updates arrive late and the
 * network is cut off. So we don't wait for updates; an alarm that's allowed during Doze wakes us
 * every 15 minutes or so, and Android allows network access for a short time after it.
 *
 * With the plug off, the phone can't tell whether it's still on the charger. So we switch the
 * plug on and look again shortly after: if no power arrived, we switch it off and try later.
 * If an alarm is set, SmartCharge then takes over and times the charge to it, as usual.
 */
object TopUp {
    private const val UNTIL_HOUR = 10
    private const val CONFIRM_AFTER = 90_000L
    private const val EVERY = 15 * MINUTE
    private const val RETRY = 30 * MINUTE
    private const val TRIES = 3
    /** Pause between attempts to reach Home Assistant; Wi-Fi can need a moment after waking. */
    @Volatile var tryPause = 3000L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("charge", Context.MODE_PRIVATE)

    private fun hour(now: Long) =
        Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)

    private fun inWindow(s: Settings, now: Long) = hour(now) >= s.smartFromHour || hour(now) < UNTIL_HOUR

    private fun enabled(s: Settings) = s.limitOn && s.topUpOn && s.haConfigured

    /** When to look next: in 15 minutes overnight, otherwise when the night starts. */
    fun nextCheck(ctx: Context, now: Long): Long? {
        val s = Settings(ctx)
        if (!enabled(s)) return null
        if (inWindow(s, now)) return now + EVERY
        return Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, s.smartFromHour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    /** Sets the next wake-up. With [ifMissing], leaves one that's already due alone. */
    fun schedule(ctx: Context, now: Long, ifMissing: Boolean = false) {
        val p = prefs(ctx)
        if (ifMissing && p.getLong("topUpNext", 0L) in (now - EVERY)..(now + EVERY)) return
        val at = nextCheck(ctx, now) ?: return
        p.edit().putLong("topUpNext", at).apply()
        wake(ctx, at, WATCH)
    }

    /** Called without power. Returns true while a top-up is being tried. */
    fun check(ctx: Context, level: Int, now: Long): Boolean {
        val s = Settings(ctx)
        val p = prefs(ctx)
        if (p.getBoolean("topUpPending", false)) {
            if (now - p.getLong("topUpTry", 0L) >= CONFIRM_AFTER) confirm(ctx, false, now)
            return true
        }
        if (!enabled(s)) return false
        if (level > s.stopAt(now) - s.topUpDrop || !inWindow(s, now)) return false
        // Not on the charger last time: leave longer between tries, up to 2 hours.
        val misses = p.getInt("topUpMisses", 0)
        if (misses > 0 && now - p.getLong("topUpTry", 0L) < RETRY * misses.coerceAtMost(4)) return false

        val ourOff = p.getBoolean("weTurnedOff", false) && now - p.getLong("offAt", 0L) < DAY
        if (!ourOff) {
            // We didn't switch it off, so only if we're home and the plug really is off.
            if (!ChargeControl.onWifi(ctx)) return false
            val state = attempt { HomeAssistant.state(s) } ?: return failed(ctx, level, "no reply", now)
            if (state != "off") {
                ChargeLog.add(ctx, now, "$level%: no top-up, as the plug is already $state but the phone has no power")
                return false
            }
        }
        // Marked before switching on, so power arriving straight away is recognised.
        p.edit().putLong("topUpTry", now).putBoolean("topUpPending", true).apply()
        var err: String? = null
        attempt { err = HomeAssistant.turn(s, true); if (err == null) true else null }
        if (err != null) {
            p.edit().putBoolean("topUpPending", false).apply()
            return failed(ctx, level, err!!, now)
        }
        ChargeLog.add(ctx, now, "$level%: plug switched on to top up")
        p.edit().putBoolean("topUpFailed", false).apply()
        wake(ctx, now + CONFIRM_AFTER, CONFIRM)
        return true
    }

    private fun <T : Any> attempt(block: () -> T?): T? {
        for (i in 1..TRIES) {
            block()?.let { return it }
            if (i < TRIES) Thread.sleep(tryPause)
        }
        return null
    }

    private fun failed(ctx: Context, level: Int, why: String, now: Long): Boolean {
        ChargeLog.add(ctx, now, "$level%: couldn't top up, Home Assistant not reached ($why)")
        val p = prefs(ctx)
        if (!p.getBoolean("topUpFailed", false)) {
            p.edit().putBoolean("topUpFailed", true).apply()
            Alerts.charge(ctx, "Couldn't top up at $level%",
                "Home Assistant didn't respond ($why). Trying again every 15 minutes or so.",
                loud = false, offerFull = false)
        }
        return false
    }

    /** Power arrived. Returns true if that was because of a top-up. */
    fun confirmPower(ctx: Context): Boolean {
        val p = prefs(ctx)
        if (p.getInt("topUpMisses", 0) != 0) p.edit().putInt("topUpMisses", 0).apply()
        if (!p.getBoolean("topUpPending", false)) return false
        p.edit().putBoolean("topUpPending", false).putBoolean("weTurnedOff", false).apply()
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx, CONFIRM))
        return true
    }

    /** Shortly after switching on: if the phone isn't on the charger, switch the plug off again. */
    fun confirm(ctx: Context, plugged: Boolean, now: Long) {
        val p = prefs(ctx)
        if (plugged || !p.getBoolean("topUpPending", false)) return   // onBattery deals with power
        // If this fails, the plug is left on: the charger is simply ready, and the limit still applies.
        val err = HomeAssistant.turn(Settings(ctx), false)
        p.edit().putBoolean("topUpPending", false).putInt("topUpMisses", p.getInt("topUpMisses", 0) + 1).apply()
        ChargeLog.add(ctx, now, "No power reached the phone, so the plug was " +
            if (err == null) "switched off again" else "left on ($err)")
    }

    /** Drop a top-up in progress without touching the plug. */
    fun cancel(ctx: Context) {
        prefs(ctx).edit().putBoolean("topUpPending", false).putInt("topUpMisses", 0).apply()
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx, CONFIRM))
    }

    private const val WATCH = 22
    private const val CONFIRM = 21

    private fun wake(ctx: Context, at: Long, code: Int) {
        ctx.getSystemService(AlarmManager::class.java)
            ?.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx, code))
    }

    private fun pending(ctx: Context, code: Int) = PendingIntent.getBroadcast(ctx, code,
        Intent(ctx, TopUpReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

/** Wakes the phone overnight to look at the battery, however deeply it's asleep. */
class TopUpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        // First, so one failure can't end the night's checks.
        TopUp.schedule(app, now)
        val awake = keepAwake(app)
        val pending = goAsync()
        Thread {
            try {
                val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = battery?.let { levelOf(it) } ?: -1
                val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
                if (level >= 0) ChargeControl.onBattery(app, level, plugged, now)
            } finally {
                letSleep(awake)
                pending.finish()
            }
        }.start()
    }
}

/** What the charge control did and why, newest first, for the Settings screen. */
object ChargeLog {
    private const val KEEP = 40

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("chargelog", Context.MODE_PRIVATE)

    @Synchronized fun add(ctx: Context, now: Long, text: String) {
        val p = prefs(ctx)
        val lines = (p.getString("log", "") ?: "").split("\n").filter { it.isNotEmpty() }
        // The same thing again: don't fill the log with it.
        if (lines.firstOrNull()?.substringAfter("  ") == text) return
        val time = SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(now))
        p.edit().putString("log", (listOf("$time  $text") + lines).take(KEEP).joinToString("\n")).apply()
    }

    fun text(ctx: Context): String = prefs(ctx).getString("log", "") ?: ""
}

/** "Travelling tomorrow": charge higher than usual until noon on the day, then back to normal. */
object Travel {
    /** Noon tomorrow, or noon today if it's tapped in the small hours. */
    fun endsAt(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = now
        if (get(Calendar.HOUR_OF_DAY) >= 4) add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, 12)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** Raises the limit and switches the plug on. Returns a line to show. Uses the network. */
    fun start(ctx: Context, now: Long): String {
        val s = Settings(ctx)
        s.travelUntil = endsAt(now)
        // Any planned start was worked out for the lower limit: plan again when power returns.
        SmartCharge.cancel(ctx)
        TopUp.cancel(ctx)
        val p = ctx.getSharedPreferences("charge", Context.MODE_PRIVATE)
        p.edit().putBoolean("done", false).putBoolean("warned", false).apply()
        if (!s.haConfigured) return "Put your phone on the charger."
        val err = HomeAssistant.turn(s, true)
        if (err != null) return "Couldn't switch the charger on ($err). Switch the plug on yourself."
        p.edit().putBoolean("weTurnedOff", false).apply()
        ChargeLog.add(ctx, now, "Travelling tomorrow: plug switched on, charging to ${s.stopAt(now)}%")
        return "Charger switched on. Make sure your phone is on it."
    }

    fun stop(ctx: Context) {
        Settings(ctx).travelUntil = 0L
    }
}
