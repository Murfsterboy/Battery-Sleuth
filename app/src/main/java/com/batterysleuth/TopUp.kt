package com.batterysleuth

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.util.Calendar

/**
 * Overnight top-up: after we switched the plug off at the limit, charge again if the battery
 * falls a set amount, so the phone isn't low in the morning when there's no alarm to time it to.
 *
 * With the plug off, the phone can't tell whether it's still on the charger. So we switch the
 * plug on and look again shortly after: if no power arrived, we switch it off and try later.
 * If an alarm is set, SmartCharge then takes over and times the charge to it, as usual.
 */
object TopUp {
    private const val UNTIL_HOUR = 10
    private const val CONFIRM_AFTER = 90_000L
    private const val RETRY = 30 * MINUTE

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("charge", Context.MODE_PRIVATE)

    private fun inWindow(s: Settings, now: Long): Boolean {
        val hour = Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)
        return hour >= s.smartFromHour || hour < UNTIL_HOUR
    }

    /** Called for battery updates without power. Returns true while a top-up is being tried. */
    fun check(ctx: Context, level: Int, now: Long): Boolean {
        val s = Settings(ctx)
        val p = prefs(ctx)
        if (p.getBoolean("topUpPending", false)) {
            // Normally confirm() has run by now; this covers a missed wake-up (e.g. a restart).
            if (now - p.getLong("topUpTry", 0L) < 2 * CONFIRM_AFTER) return true
            confirm(ctx, false)
            return true
        }
        if (!(s.limitOn && s.topUpOn && s.haConfigured)) return false
        if (!p.getBoolean("weTurnedOff", false) || now - p.getLong("offAt", 0L) >= DAY) return false
        if (level > s.stopAt(now) - s.topUpDrop || !inWindow(s, now)) return false
        if (now - p.getLong("topUpTry", 0L) < RETRY) return false
        // Marked before switching on, so power arriving straight away is recognised.
        p.edit().putLong("topUpTry", now).putBoolean("topUpPending", true).apply()
        if (HomeAssistant.turn(s, true) != null) {
            p.edit().putBoolean("topUpPending", false).apply()
            return false
        }
        ctx.getSystemService(AlarmManager::class.java)
            ?.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + CONFIRM_AFTER, pending(ctx))
        return true
    }

    /** Power arrived. Returns true if that was because of a top-up. */
    fun confirmPower(ctx: Context): Boolean {
        val p = prefs(ctx)
        if (!p.getBoolean("topUpPending", false)) return false
        p.edit().putBoolean("topUpPending", false).putBoolean("weTurnedOff", false).apply()
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx))
        return true
    }

    /** Shortly after switching on: if the phone isn't on the charger, switch the plug off again. */
    fun confirm(ctx: Context, plugged: Boolean) {
        val p = prefs(ctx)
        if (plugged || !p.getBoolean("topUpPending", false)) return   // onBattery deals with power
        // If this fails, the plug is left on: the charger is simply ready, and the limit still applies.
        HomeAssistant.turn(Settings(ctx), false)
        p.edit().putBoolean("topUpPending", false).apply()
    }

    /** Drop a top-up in progress without touching the plug. */
    fun cancel(ctx: Context) {
        prefs(ctx).edit().putBoolean("topUpPending", false).apply()
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx))
    }

    private fun pending(ctx: Context) = PendingIntent.getBroadcast(ctx, 21,
        Intent(ctx, TopUpReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

class TopUpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pending = goAsync()
        Thread {
            try {
                TopUp.confirm(app, plugged)
            } finally {
                pending.finish()
            }
        }.start()
    }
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
        return "Charger switched on. Make sure your phone is on it."
    }

    fun stop(ctx: Context) {
        Settings(ctx).travelUntil = 0L
    }
}
