package com.keypresser.touch

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager

/**
 * Tiny translucent activity used to turn the screen on cleanly (API 24+).
 * Never stores or bypasses a secure PIN/pattern lock.
 */
class WakeActivity : Activity() {
    companion object {
        /**
         * Turns the screen on and checks the lock screen.
         * Never stores or bypasses a secure PIN/pattern lock.
         * Returns Triple(locked, secure, message).
         */
        fun wake(ctx: Context): Triple<Boolean, Boolean, String> {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = try {
                @Suppress("DEPRECATION")
                pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "keypresser:wake"
                ).apply { acquire(5000L) }
            } catch (_: Throwable) { null }
            try {
                val i = Intent(ctx, WakeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                ctx.startActivity(i)
            } catch (_: Throwable) {}
            Thread.sleep(700)
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val locked = try {
                if (Build.VERSION.SDK_INT >= 22) km.isKeyguardLocked else km.inKeyguardRestrictedInputMode()
            } catch (_: Throwable) { false }
            val secure = try {
                if (Build.VERSION.SDK_INT >= 23) km.isDeviceSecure else km.isKeyguardSecure
            } catch (_: Throwable) { false }
            try { wl?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
            if (!locked) return Triple(false, secure, "screen is on")
            if (secure) return Triple(true, true, "screen on - the phone has a PIN, unlock it by hand")
            val svc = KPService.inst ?: return Triple(true, false, "screen on - turn on Accessibility to swipe up")
            val dm = ctx.resources.displayMetrics
            var (w, h) = dm.widthPixels to dm.heightPixels
            svc.rootSize()?.let { w = it.first; h = it.second }
            svc.swipe(w * 0.5f, h * 0.82f, w * 0.5f, h * 0.22f, 300L)
            return Triple(false, false, "screen on - unlocked")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                if (km.isKeyguardLocked && !km.isKeyguardSecure) {
                    km.requestDismissKeyguard(this, null)
                }
            }
        } catch (_: Throwable) {}
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 600)
    }
}
