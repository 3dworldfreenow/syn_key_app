package com.keypresser.touch

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * ⏰ Start later timer saved in settings.json so it survives app restarts.
 * Keeps the CPU awake (and signals Overlay / MainActivity to keep the screen on)
 * when awake=true.
 */
object Sched {
    @Volatile var atMs: Long = 0L
    @Volatile var awake: Boolean = false
    @Volatile var atText: String = ""
    private val main = Handler(Looper.getMainLooper())
    private var tick: Runnable? = null
    private var wl: PowerManager.WakeLock? = null
    private var appCtx: Context? = null
    private const val MAX_MS = 7L * 24L * 3600L * 1000L

    val active: Boolean get() = atMs > 0L

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        val o = Store.settings.optJSONObject("sched") ?: return
        val savedAt = o.optLong("at", 0L)
        if (savedAt <= System.currentTimeMillis()) {
            Store.settings.remove("sched")
            Store.saveSettings()
            return
        }
        atMs = savedAt
        awake = o.optBoolean("awake", true)
        atText = o.optString("at_text", fmtTime(savedAt))
        arm(ctx.applicationContext)
    }

    private fun fmtTime(ms: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = ms }
        return String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }

    fun formatLeft(leftSec: Long): String {
        val s = maxOf(0L, leftSec)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%02d:%02d", m, sec)
    }

    fun json(): JSONObject? {
        val target = atMs
        if (target <= 0L) return null
        val left = maxOf(0L, (target - System.currentTimeMillis() + 500L) / 1000L)
        return JSONObject()
            .put("at", target / 1000.0)
            .put("left", left)
            .put("awake", awake)
            .put("at_text", atText)
    }

    fun schedule(ctx: Context, c: JSONObject): Pair<Boolean, String> {
        val app = ctx.applicationContext
        appCtx = app
        val now = System.currentTimeMillis()
        val target: Long = when {
            c.optString("at").trim().isNotEmpty() -> {
                val raw = c.optString("at").trim()
                val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(raw)
                    ?: return false to "✖ write time like 14:30"
                val hh = m.groupValues[1].toIntOrNull() ?: return false to "✖ bad hour"
                val mm = m.groupValues[2].toIntOrNull() ?: return false to "✖ bad minute"
                if (hh !in 0..23 || mm !in 0..59) return false to "✖ time must be 00:00–23:59"
                val cal = Calendar.getInstance().apply {
                    timeInMillis = now
                    set(Calendar.HOUR_OF_DAY, hh)
                    set(Calendar.MINUTE, mm)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
                cal.timeInMillis
            }
            c.has("hours") -> {
                val h = K.fnum(c.opt("hours"), 0.0)
                if (h <= 0.0) return false to "✖ hours must be > 0"
                now + (h * 3600_000.0).toLong()
            }
            c.has("minutes") -> {
                val min = K.fnum(c.opt("minutes"), 0.0)
                if (min <= 0.0) return false to "✖ minutes must be > 0"
                now + (min * 60_000.0).toLong()
            }
            else -> return false to "✖ give minutes, hours or at (HH:mm)"
        }
        val diff = target - now
        if (diff <= 0L) return false to "✖ time is in the past"
        if (diff > MAX_MS) return false to "✖ max 7 days ahead"

        atMs = target
        awake = c.optBoolean("awake", true)
        atText = fmtTime(target)
        Store.settings.put(
            "sched",
            JSONObject().put("at", atMs).put("awake", awake).put("at_text", atText)
        )
        Store.saveSettings()
        arm(app)
        Engine.rev++
        Remote.poke()
        val leftStr = formatLeft((diff + 500L) / 1000L)
        return true to "⏰ starts at $atText (in $leftStr)"
    }

    fun cancel(ctx: Context? = null, quiet: Boolean = false) {
        val had = atMs > 0L
        atMs = 0L
        awake = false
        atText = ""
        tick?.let { main.removeCallbacks(it) }
        tick = null
        releaseWakeLock()
        Store.settings.remove("sched")
        try { Store.saveSettings() } catch (_: Throwable) {}
        val c = ctx ?: appCtx
        if (c != null) main.post { Overlay.hideSchedPanel() }
        main.post { Api.activity?.refreshKeepScreenOn() }
        if (had && !quiet) {
            Engine.rev++
            Remote.poke()
        }
    }

    fun runNow(ctx: Context? = null) {
        val c = ctx ?: appCtx ?: return
        cancel(c, quiet = true)
        Engine.rev++
        Remote.poke()
        main.post {
            val a = Api.activity
            if (a != null) a.startRun()
            else if (KPService.inst != null) {
                Overlay.showPanel(c)
                Engine.start(c)
            }
        }
    }

    private fun arm(ctx: Context) {
        tick?.let { main.removeCallbacks(it) }
        if (awake) acquireWakeLock(ctx) else releaseWakeLock()
        main.post {
            Api.activity?.refreshKeepScreenOn()
            Overlay.showSchedPanel(ctx)
        }
        val r = object : Runnable {
            override fun run() {
                if (atMs <= 0L) return
                val left = atMs - System.currentTimeMillis()
                if (left <= 0L) {
                    runNow(ctx)
                    return
                }
                main.postDelayed(this, minOf(1000L, maxOf(100L, left)))
            }
        }
        tick = r
        main.post(r)
    }

    fun acquireWakeLock(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wl == null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "keypresser:keepawake")
                    .apply { setReferenceCounted(false) }
            }
            if (wl?.isHeld != true) wl?.acquire(MAX_MS)
        } catch (_: Throwable) {}
    }

    fun releaseWakeLock() {
        try {
            if (!Engine.running && !(active && awake)) {
                wl?.let { if (it.isHeld) it.release() }
            }
        } catch (_: Throwable) {}
    }
}
