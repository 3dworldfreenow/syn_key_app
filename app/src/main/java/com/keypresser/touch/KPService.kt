package com.keypresser.touch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The accessibility service: this is what lets KeyPresser tap, swipe,
 * press Back/Home, read text on screen and type into other apps.
 */
class KPService : AccessibilityService() {

    companion object {
        @Volatile
        var inst: KPService? = null
        @Volatile
        var onEvent: ((AccessibilityEvent) -> Unit)? = null
    }

    data class Hit(val text: String, val rect: Rect, val node: AccessibilityNodeInfo? = null)

    override fun onServiceConnected() {
        super.onServiceConnected()
        inst = this
        // the service starts with the phone - so does the server connection
        try {
            Store.init(this)
            Engine.onDone = { _ -> Remote.poke() }
            Engine.onStepPic = { lbl, ok, proj -> Remote.maybeSendStepPic(lbl, ok, proj) }
            Engine.onRunReport = { rep -> Remote.sendRunReport(rep) }
            Sched.init(applicationContext)
            Remote.ensure(applicationContext)
        } catch (_: Exception) {}
    }

    /** Full screen size in pixels (as in screen pictures). */
    fun rootSize(): Pair<Int, Int>? = try {
        val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        if (Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        else { val m = android.util.DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m); m.widthPixels to m.heightPixels }
    } catch (e: Exception) { null }

    /** 📸 A picture of the screen (Android 11+). */
    fun shot(done: (android.graphics.Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) { done(null); return }
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(r: ScreenshotResult) {
                        val hb = r.hardwareBuffer
                        val bm = try {
                            android.graphics.Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                                ?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        } catch (e: Exception) { null }
                        hb.close()
                        done(bm)
                    }
                    override fun onFailure(code: Int) { done(null) }
                })
        } catch (e: Exception) { done(null) }
    }

    override fun onDestroy() {
        inst = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) {
            try { onEvent?.invoke(event) } catch (_: Throwable) {}
        }
    }

    override fun onInterrupt() {}

    // ------------------------------------------------------------ gestures
    private fun gesture(path: Path, durationMs: Long): Boolean {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true; latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        if (!sent) return false
        latch.await(durationMs + 3000, TimeUnit.MILLISECONDS)
        return ok
    }

    fun tap(x: Float, y: Float, kind: String = "Tap"): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return when (kind) {
            "Long press" -> gesture(p, 800)
            "Double tap" -> {
                val a = gesture(p, 50)
                Thread.sleep(90)
                a && gesture(Path().apply { moveTo(x, y) }, 50)
            }
            else -> gesture(p, 60)
        }
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return gesture(p, ms.coerceIn(50, 10000))
    }

    /** Replay a recorded touch path with its original duration. */
    fun replayGesture(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
        if (points.isEmpty()) return false
        val p = Path().apply {
            moveTo(points[0].first, points[0].second)
            for (i in 1 until points.size) {
                lineTo(points[i].first, points[i].second)
            }
        }
        return gesture(p, durationMs.coerceIn(30L, 10000L))
    }

    /** True if an on-screen keyboard (IME) window is currently visible. */
    fun isImeOpen(): Boolean = try {
        windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    } catch (_: Throwable) { false }

    /**
     * Find short visible text (1–40 chars) under ([x], [y]) along with how many times
     * that exact text appears on screen (case-insensitive).
     */
    fun findShortTextAt(x: Int, y: Int): Pair<String, Int>? {
        val hits = visibleTexts()
        var best: Hit? = null
        var bestArea = Long.MAX_VALUE
        for (h in hits) {
            val t = h.text.trim()
            if (t.isEmpty() || t.length > 40) continue
            if (!h.rect.contains(x, y)) continue
            val area = h.rect.width().toLong() * h.rect.height().toLong()
            if (area in 1 until bestArea) {
                bestArea = area
                best = h
            }
        }
        val chosen = best ?: return null
        val kw = chosen.text.trim()
        val count = hits.count { it.text.trim().equals(kw, ignoreCase = true) }
        return kw to count
    }

    fun nav(which: String): Boolean = performGlobalAction(
        when (which) {
            "Home" -> GLOBAL_ACTION_HOME
            "Recent apps" -> GLOBAL_ACTION_RECENTS
            "Notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "Quick settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> GLOBAL_ACTION_BACK
        }
    )

    // ------------------------------------------------------------ screen text
    private fun roots(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                val r = w.root ?: continue
                if (r.packageName?.toString() == packageName) continue  // skip our overlay
                out.add(r)
            }
        } catch (_: Exception) {
        }
        if (out.isEmpty()) rootInActiveWindow?.let { out.add(it) }
        return out
    }

    private fun walk(n: AccessibilityNodeInfo?, depth: Int, f: (AccessibilityNodeInfo) -> Unit) {
        if (n == null || depth > 60) return
        f(n)
        for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, f)
    }

    private fun nodeText(n: AccessibilityNodeInfo): String {
        val t = n.text?.toString()
        if (!t.isNullOrBlank()) return t
        return n.contentDescription?.toString() ?: ""
    }

    /** All visible texts with their positions, top-to-bottom. */
    fun visibleTexts(): List<Hit> {
        val out = mutableListOf<Hit>()
        for (r in roots()) {
            walk(r, 0) { n ->
                val t = nodeText(n)
                if (t.isNotBlank() && n.isVisibleToUser) {
                    val rect = Rect()
                    n.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) out.add(Hit(t.trim(), rect, n))
                }
            }
        }
        return out.sortedWith(compareBy({ it.rect.top / 12 }, { it.rect.left }))
    }

    /** Where characters [start, end) of a text node are on screen (Android 8+). */
    fun spotOf(n: AccessibilityNodeInfo, start: Int, end: Int): Rect? {
        if (Build.VERSION.SDK_INT < 26 || end <= start) return null
        return try {
            val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
            if (n.availableExtraData?.contains(key) != true) return null
            val args = Bundle()
            args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
            args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, end - start)
            if (!n.refreshWithExtraData(key, args)) return null
            @Suppress("DEPRECATION")
            val arr = n.extras.getParcelableArray(key) ?: return null
            var u: android.graphics.RectF? = null
            for (p in arr) {
                val r = p as? android.graphics.RectF ?: continue
                if (r.width() <= 0f) continue
                if (u == null) u = android.graphics.RectF(r) else u.union(r)
            }
            u?.let { Rect(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt()) }
        } catch (e: Exception) { null }
    }

    fun screenText(): String = visibleTexts().joinToString("\n") { it.text }

    // ------------------------------------------------------------ typing
    private fun focusedBox(): AccessibilityNodeInfo? {
        for (r in roots()) r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        var t: AccessibilityNodeInfo? = null
        for (r in roots()) { walk(r, 0) { n -> if (t == null && n.isEditable && n.isVisibleToUser) t = n }; if (t != null) break }
        return t
    }

    /** Enter / Send on the keyboard (Android 11+). */
    fun imeEnter(): Boolean {
        val t = focusedBox() ?: return false
        return if (Build.VERSION.SDK_INT >= 30) t.performAction(android.R.id.accessibilityActionImeEnter) else false
    }

    fun backspace(): Boolean {
        val t = focusedBox() ?: return false
        val now = t.text?.toString() ?: return false
        if (now.isEmpty()) return true
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, now.dropLast(1))
        return t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Paste at the cursor (like Ctrl+V); falls back to adding the text. */
    fun paste(text: String, enter: Boolean): Boolean {
        val t = focusedBox() ?: return false
        if (!t.isFocused) t.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        var ok = try {
            cm.setPrimaryClip(ClipData.newPlainText("KeyPresser", text)); t.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) { false }
        if (!ok) return typeText(text, true, enter)
        if (enter && Build.VERSION.SDK_INT >= 30) { Thread.sleep(150); t.performAction(android.R.id.accessibilityActionImeEnter) }
        return ok
    }

    fun typeText(text: String, append: Boolean, enter: Boolean): Boolean {
        var target: AccessibilityNodeInfo? = null
        for (r in roots()) {
            target = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (target != null) break
        }
        if (target == null) {
            // no focused box: use the first editable box on screen
            for (r in roots()) {
                walk(r, 0) { n -> if (target == null && n.isEditable && n.isVisibleToUser) target = n }
                if (target != null) break
            }
        }
        val t = target ?: return false
        if (!t.isFocused) t.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val now = if (append) (t.text?.toString() ?: "") else ""
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, now + text)
        var ok = t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            // fall back to clipboard + paste
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("KeyPresser", text))
            ok = t.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        if (enter && Build.VERSION.SDK_INT >= 30) {
            Thread.sleep(150)
            t.performAction(android.R.id.accessibilityActionImeEnter)
        }
        return ok
    }

    // ------------------------------------------------------------ airplane mode
    private fun matchesAirplane(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        val low = s.lowercase()
        return low.contains("airplane") || low.contains("aeroplane") ||
            low.contains("flight mode") || low.contains("plane")
    }

    private fun isTileOn(n: AccessibilityNodeInfo): Boolean {
        if (n.isChecked) return true
        if (Build.VERSION.SDK_INT >= 30) {
            val sd = n.stateDescription?.toString()?.trim()?.lowercase() ?: ""
            if (sd == "on" || Regex("\\bon\\b").containsMatchIn(sd) && !sd.contains("off")) return true
        }
        for (i in 0 until n.childCount) {
            val ch = n.getChild(i) ?: continue
            if (ch.isChecked) return true
            if (Build.VERSION.SDK_INT >= 30) {
                val csd = ch.stateDescription?.toString()?.trim()?.lowercase() ?: ""
                if (csd == "on" || Regex("\\bon\\b").containsMatchIn(csd) && !csd.contains("off")) return true
            }
        }
        return false
    }

    private fun findAirplaneTile(): AccessibilityNodeInfo? {
        var direct: AccessibilityNodeInfo? = null
        var fallback: AccessibilityNodeInfo? = null
        for (r in roots()) {
            walk(r, 0) { n ->
                if (!n.isVisibleToUser) return@walk
                val rect = Rect()
                n.getBoundsInScreen(rect)
                if (rect.width() <= 0 || rect.height() <= 0) return@walk
                val matched = matchesAirplane(n.text?.toString()) ||
                    matchesAirplane(n.contentDescription?.toString())
                if (!matched) return@walk
                if (n.isClickable) {
                    if (direct == null) direct = n
                } else if (fallback == null) {
                    var p = n.parent
                    var hops = 0
                    while (p != null && hops < 4) {
                        if (p.isClickable && p.isVisibleToUser) {
                            fallback = p
                            break
                        }
                        p = p.parent
                        hops++
                    }
                }
            }
            if (direct != null) return direct
        }
        return direct ?: fallback
    }

    private fun openQuickSettingsAndFindTile(): AccessibilityNodeInfo? {
        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        Thread.sleep(800)
        findAirplaneTile()?.let { return it }
        val dm = resources.displayMetrics
        var (w, h) = dm.widthPixels to dm.heightPixels
        rootSize()?.let { w = it.first; h = it.second }
        // Try 2: swipe Quick Settings down once more
        swipe(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.78f, 300L)
        Thread.sleep(650)
        findAirplaneTile()?.let { return it }
        // Try 3: swipe left to next tile page
        swipe(w * 0.85f, h * 0.35f, w * 0.15f, h * 0.35f, 300L)
        Thread.sleep(650)
        return findAirplaneTile()
    }

    private fun clickTile(node: AccessibilityNodeInfo, preferTap: Boolean = false): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!preferTap && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return if (rect.width() > 0 && rect.height() > 0) tap(rect.exactCenterX(), rect.exactCenterY()) else false
    }

    private fun isShadeOpen(): Boolean {
        return try {
            if (findAirplaneTile() != null) return true
            val dm = resources.displayMetrics
            var h = dm.heightPixels
            rootSize()?.let { h = it.second }
            windows.any { w ->
                val r = w.root ?: return@any false
                if (r.packageName?.toString() != "com.android.systemui") return@any false
                val b = Rect()
                w.getBoundsInScreen(b)
                b.height() > h / 3
            }
        } catch (_: Throwable) { false }
    }

    private fun closeQS() {
        if (Build.VERSION.SDK_INT >= 31) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            Thread.sleep(300)
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
        Thread.sleep(300)
        if (isShadeOpen()) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            Thread.sleep(250)
        }
    }

    private fun hasValidatedInternet(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Throwable) { false }

    /**
     * Cycles Airplane mode via Quick Settings (ON for [secs], then OFF) and waits up to
     * [waitNet] seconds for validated internet. Never bypasses a PIN/pattern lock.
     */
    fun airplaneCycle(
        secs: Int = 20,
        waitNet: Int = 60,
        isStopped: () -> Boolean = { false },
        onStatus: ((String) -> Unit)? = null
    ): Pair<Boolean, String> {
        val dur = secs.coerceIn(1, 600)
        val netTimeout = waitNet.coerceIn(0, 600)

        // 1) Screen must be on (and unlocked if PIN/pattern).
        val (locked, secure, _) = WakeActivity.wake(this)
        if (locked && secure) return false to "unlock the phone first"
        if (locked) Thread.sleep(300)

        // 2) Open Quick Settings & find the tile (up to 3 tries).
        var tile = openQuickSettingsAndFindTile()
        if (tile == null) {
            closeQS()
            return false to "✖ the airplane tile was not found in Quick Settings"
        }

        val wasOn = isTileOn(tile)
        if (!wasOn) {
            // Turn ON and verify it really went on (retry once if needed)
            clickTile(tile)
            Thread.sleep(600)
            var onTile = findAirplaneTile()
            if (onTile != null && !isTileOn(onTile)) {
                clickTile(onTile, preferTap = true)
                Thread.sleep(600)
                onTile = findAirplaneTile()
            }
            if (onTile != null && !isTileOn(onTile)) {
                closeQS()
                return false to "✖ could not turn airplane mode on"
            }
            closeQS()

            // Wait [dur] seconds (always proceed to turn OFF even if stop was requested)
            val endAt = SystemClock.elapsedRealtime() + dur * 1000L
            var lastShown = -1
            while (!isStopped()) {
                val leftMs = endAt - SystemClock.elapsedRealtime()
                if (leftMs <= 0L) break
                val leftSec = ((leftMs + 999L) / 1000L).toInt()
                if (leftSec != lastShown) {
                    lastShown = leftSec
                    onStatus?.invoke("✈ airplane mode… ${leftSec}s left")
                }
                Thread.sleep(minOf(250L, leftMs))
            }

            // Re-open Quick Settings to turn OFF
            tile = openQuickSettingsAndFindTile()
            if (tile == null) {
                closeQS()
                return false to "✖ the airplane tile was not found in Quick Settings"
            }
        }

        // Turn OFF and verify it really went off (retry once if needed)
        clickTile(tile)
        Thread.sleep(600)
        var verifyTile = findAirplaneTile()
        if (verifyTile != null && isTileOn(verifyTile)) {
            clickTile(verifyTile, preferTap = true)
            Thread.sleep(600)
            verifyTile = findAirplaneTile()
        }
        val stillOn = verifyTile != null && isTileOn(verifyTile)
        closeQS()
        if (stillOn) {
            return false to "✖ could not turn airplane mode off"
        }

        // Wait up to [netTimeout] seconds for validated internet
        if (netTimeout > 0) {
            onStatus?.invoke("✈ waiting for internet…")
            var elapsed = 0
            while (elapsed < netTimeout && !isStopped()) {
                if (hasValidatedInternet()) {
                    val msg = if (wasOn) "✈ off again · internet back in $elapsed s"
                    else "✈ on $dur s, off again · internet back in $elapsed s"
                    return true to msg
                }
                Thread.sleep(1000)
                elapsed++
            }
            if (hasValidatedInternet()) {
                val msg = if (wasOn) "✈ off again · internet back in $elapsed s"
                else "✈ on $dur s, off again · internet back in $elapsed s"
                return true to msg
            }
            return false to "✈ off again but no internet after $netTimeout s"
        }
        val msg = if (wasOn) "✈ off again" else "✈ on $dur s, off again"
        return true to msg
    }
}
