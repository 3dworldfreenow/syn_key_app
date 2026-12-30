package com.keypresser.touch

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

/**
 * Floating screen recorder: captures touches/swipes on a transparent overlay,
 * replays them unchanged through KPService, watches IME typing as one text step,
 * and inserts validated steps into the open sequence on stop.
 */
object Recorder {
    @Volatile var recording = false
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var wmgr: WindowManager? = null
    private var hostCtx: Context? = null
    private var layerView: TouchLayer? = null
    private var layerLp: WindowManager.LayoutParams? = null
    private var barView: View? = null
    private var barLp: WindowManager.LayoutParams? = null
    private var countView: TextView? = null
    private var dialogView: View? = null

    private var optWords = false
    private var optWaits = false
    private var optAfter = -1
    private var startedAtMs = 0L
    private var lastStepMs = 0L
    private var replaying = false
    private var imeVisible = false
    private var dialogOpen = false

    private val steps = mutableListOf<JSONObject>()
    private var lastTapAt = 0L
    private var lastTapX = -1000f
    private var lastTapY = -1000f
    private val backTimes = ArrayDeque<Long>()

    private var pendingText = ""
    private var pendingKey = ""
    private var watcher: Runnable? = null
    private var resetNote: Runnable? = null

    private const val MAX_STEPS = 300
    private const val MAX_DURATION_MS = 30L * 60L * 1000L
    private const val MOVE_SLOP_PX = 24f
    private const val LONG_PRESS_MS = 500L
    private const val DOUBLE_TAP_MS = 300L
    private const val DOUBLE_TAP_PX = 40f

    @Suppress("DEPRECATION")
    private fun overlayType(): Int =
        if (KPService.inst != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        else if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

    fun start(ctx: Context, words: Boolean, waits: Boolean, after: Int) {
        if (recording) return
        val svc = KPService.inst ?: return
        appCtx = ctx.applicationContext
        hostCtx = svc
        wmgr = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        optWords = words
        optWaits = waits
        optAfter = after
        startedAtMs = SystemClock.elapsedRealtime()
        lastStepMs = startedAtMs
        replaying = false
        imeVisible = false
        dialogOpen = false
        steps.clear()
        lastTapAt = 0L
        lastTapX = -1000f
        lastTapY = -1000f
        backTimes.clear()
        pendingText = ""
        pendingKey = ""
        recording = true

        KPService.onEvent = { ev -> onEvent(ev) }
        main.post {
            showTouchLayer(svc)
            showBar(svc)
            startWatcher()
        }
    }

    private fun startWatcher() {
        watcher?.let { main.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (!recording) return
                val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                if (elapsed >= MAX_DURATION_MS || steps.size >= MAX_STEPS) {
                    stop()
                    return
                }
                val imeNow = KPService.inst?.isImeOpen() ?: false
                if (imeNow != imeVisible) {
                    imeVisible = imeNow
                    updateLayerTouchable()
                    if (!imeNow) flushTypedText()
                }
                main.postDelayed(this, 250L)
            }
        }
        watcher = r
        main.postDelayed(r, 250L)
    }

    private fun updateLayerTouchable() {
        val v = layerView ?: return
        val lp = layerLp ?: return
        val wm = wmgr ?: return
        val passThrough = replaying || imeVisible || dialogOpen
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (passThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0)
        if (lp.flags != flags) {
            lp.flags = flags
            try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
        }
    }

    private fun showTouchLayer(ctx: Context) {
        val wm = wmgr ?: return
        val v = TouchLayer(ctx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        layerView = v
        layerLp = lp
        try { wm.addView(v, lp) } catch (_: Throwable) {}
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBar(ctx: Context) {
        val wm = wmgr ?: return
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xEE181F2A.toInt())
                cornerRadius = Ui.dp(ctx, 14).toFloat()
                setStroke(Ui.dp(ctx, 1), 0xFF3949AB.toInt())
            }
            val p = Ui.dp(ctx, 6)
            setPadding(p, p, p, p)
        }

        val topRow = Ui.row(ctx).apply {
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            layoutParams = lp
        }
        val handle = TextView(ctx).apply {
            text = "⠿  ⏺ 0 steps"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(Ui.dp(ctx, 8), Ui.dp(ctx, 4), Ui.dp(ctx, 12), Ui.dp(ctx, 4))
        }
        countView = handle
        topRow.addView(handle)
        val stopTop = miniBtn(ctx, "⏹ Stop", 0xFFC62828.toInt()) { stop() }
        val undoTop = miniBtn(ctx, "↶ Undo", 0xFF455A64.toInt()) { undo() }
        topRow.addView(stopTop)
        topRow.addView(undoTop)
        box.addView(topRow)

        val btnRow = Ui.row(ctx)
        btnRow.addView(miniBtn(ctx, "⏱ Wait", 0xFF283593.toInt()) { promptNumber("⏱ Wait seconds", 3, 1, 600) { s ->
            addStep(JSONObject().put("type", "wait").put("amin", s).put("amax", s).put("name", "Wait $s s"), isWaitStep = true)
        } })
        btnRow.addView(miniBtn(ctx, "✈ Airplane", 0xFF00695C.toInt()) { promptNumber("✈ Airplane seconds", 20, 1, 600) { s ->
            addStep(
                JSONObject()
                    .put("type", "airplane")
                    .put("secs", s)
                    .put("wait_net", 60)
                    .put("on_no", "Continue")
                    .put("name", "Airplane mode $s s")
            )
        } })
        btnRow.addView(miniBtn(ctx, "◀ Back", 0xFF37474F.toInt()) { onBarBack() })
        btnRow.addView(miniBtn(ctx, "🏠 Home", 0xFF37474F.toInt()) {
            flushTypedText()
            KPService.inst?.nav("Home")
            addStep(JSONObject().put("type", "key").put("key", "Home").put("name", "Home"))
        })
        btnRow.addView(miniBtn(ctx, "▦ Recent", 0xFF37474F.toInt()) {
            flushTypedText()
            KPService.inst?.nav("Recent apps")
            addStep(JSONObject().put("type", "key").put("key", "Recent apps").put("name", "Recent apps"))
        })
        btnRow.addView(miniBtn(ctx, "📱 App", 0xFF1565C0.toInt()) { promptApp() })
        btnRow.addView(miniBtn(ctx, "⌨ Text", 0xFFEF6C00.toInt()) { promptText() })

        val scroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(btnRow)
        }
        val maxW = minOf(Ui.dp(ctx, 360), ctx.resources.displayMetrics.widthPixels - Ui.dp(ctx, 20))
        box.addView(scroll, LinearLayout.LayoutParams(maxW, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(ctx, 4)
        })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.x = 0
        lp.y = Ui.dp(ctx, 44)

        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = sx + (e.rawX - dx).toInt()
                    lp.y = sy + (e.rawY - dy).toInt()
                    try { wm.updateViewLayout(box, lp) } catch (_: Throwable) {}
                }
            }
            true
        }

        barView = box
        barLp = lp
        try { wm.addView(box, lp) } catch (_: Throwable) {}
    }

    private fun miniBtn(ctx: Context, label: String, bg: Int, onClick: () -> Unit): TextView {
        return TextView(ctx).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            background = Ui.round(bg, Ui.dp(ctx, 8).toFloat())
            val ph = Ui.dp(ctx, 10)
            val pv = Ui.dp(ctx, 8)
            setPadding(ph, pv, ph, pv)
            minHeight = Ui.dp(ctx, 36)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = Ui.dp(ctx, 5)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun onBarBack() {
        flushTypedText()
        val now = SystemClock.elapsedRealtime()
        backTimes.addLast(now)
        while (backTimes.isNotEmpty() && now - backTimes.first() > 1500L) backTimes.removeFirst()
        if (backTimes.size >= 3) {
            stop()
            return
        }
        KPService.inst?.nav("Back")
        addStep(JSONObject().put("type", "key").put("key", "Back").put("name", "Back"))
    }

    private fun updateCount() {
        main.post {
            resetNote?.let { main.removeCallbacks(it); resetNote = null }
            val n = steps.size
            countView?.text = "⠿  ⏺ $n ${if (n == 1) "step" else "steps"}"
        }
    }

    private fun showBarNote(msg: String) {
        main.post {
            countView?.text = "⠿  $msg"
            resetNote?.let { main.removeCallbacks(it) }
            val r = Runnable {
                resetNote = null
                if (recording) updateCount()
            }
            resetNote = r
            main.postDelayed(r, 2500L)
        }
    }

    private fun applyWaits(st: JSONObject, isWaitStep: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (optWaits && steps.isNotEmpty()) {
            val prev = steps.last()
            if (prev.optString("type") != "wait") {
                val rawSec = ((now - lastStepMs) / 1000.0).coerceIn(0.0, 60.0)
                val rounded = (rawSec * 2.0).roundToLong() / 2.0
                prev.put("amin", rounded).put("amax", minOf(60.0, rounded + 0.5))
            }
        }
        if (!isWaitStep) {
            st.put("amin", 0.5).put("amax", 1.0)
        }
        lastStepMs = now
    }

    private fun addStep(st: JSONObject, isWaitStep: Boolean = false) {
        if (!recording) return
        applyWaits(st, isWaitStep)
        steps.add(st)
        updateCount()
        if (steps.size >= MAX_STEPS) {
            main.post { stop() }
        }
    }

    private fun undo() {
        if (steps.isEmpty()) return
        steps.removeAt(steps.size - 1)
        lastTapAt = 0L
        updateCount()
    }

    // ------------------------------------------------------------ IME typing
    private fun onEvent(ev: AccessibilityEvent) {
        if (!recording) return
        val pkg = ev.packageName?.toString() ?: ""
        if (pkg == appCtx?.packageName) return
        when (ev.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                main.post {
                    val imeNow = KPService.inst?.isImeOpen() ?: false
                    if (imeNow != imeVisible) {
                        imeVisible = imeNow
                        updateLayerTouchable()
                        if (!imeNow) flushTypedText()
                    }
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val src = try { ev.source } catch (_: Throwable) { null }
                val key = pkg + "|" + (try { src?.viewIdResourceName ?: "" } catch (_: Throwable) { "" }) +
                    "|" + ev.className?.toString()
                val isPw = ev.isPassword || (try { src?.isPassword == true } catch (_: Throwable) { false })
                if (isPw) {
                    if (pendingText.isNotEmpty() && pendingKey.isNotEmpty() && pendingKey != key) {
                        flushTypedText()
                    } else {
                        pendingText = ""
                        pendingKey = ""
                    }
                    showBarNote("🔒 password not recorded")
                    return
                }
                val srcText = try { src?.text?.toString() } catch (_: Throwable) { null }
                val evtText = ev.text?.joinToString("") ?: ""
                val text = (if (!srcText.isNullOrEmpty()) srcText else evtText)
                if (pendingText.isNotEmpty() && pendingKey.isNotEmpty() && pendingKey != key) {
                    flushTypedText()
                }
                pendingKey = key
                pendingText = text
            }
        }
    }

    private fun flushTypedText() {
        val t = pendingText
        pendingText = ""
        pendingKey = ""
        if (t.isBlank()) return
        val short = t.replace("\n", " ").take(24)
        addStep(
            JSONObject()
                .put("type", "paste")
                .put("source", "fixed")
                .put("text", t)
                .put("how", "type")
                .put("name", "Type “$short”")
        )
    }

    // ------------------------------------------------------------ bar dialogs
    private fun closeDialog() {
        val wm = wmgr
        val dv = dialogView
        dialogView = null
        dialogOpen = false
        if (wm != null && dv != null) {
            try { wm.removeView(dv) } catch (_: Throwable) {}
        }
        updateLayerTouchable()
    }

    private fun showDialog(build: (LinearLayout, Context) -> Unit) {
        val ctx = hostCtx ?: return
        val wm = wmgr ?: return
        closeDialog()
        dialogOpen = true
        updateLayerTouchable()
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0x66000000)
            val p = Ui.dp(ctx, 20)
            setPadding(p, p, p, p)
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(Color.WHITE, Ui.dp(ctx, 14).toFloat())
            val p = Ui.dp(ctx, 16)
            setPadding(p, p, p, p)
        }
        build(card, ctx)
        wrap.addView(card, LinearLayout.LayoutParams(
            minOf(Ui.dp(ctx, 340), ctx.resources.displayMetrics.widthPixels - Ui.dp(ctx, 40)),
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        dialogView = wrap
        try { wm.addView(wrap, lp) } catch (_: Throwable) { closeDialog() }
    }

    private fun promptNumber(title: String, def: Int, lo: Int, hi: Int, onOk: (Int) -> Unit) {
        flushTypedText()
        showDialog { card, ctx ->
            card.addView(Ui.label(ctx, title, 16f, true))
            val ed = Ui.edit(ctx, def.toString(), number = true)
            card.addView(Ui.full(ed, 8))
            val r = Ui.row(ctx)
            r.addView(Ui.weight(Ui.soft(ctx, "Cancel") { closeDialog() }))
            r.addView(Ui.weight(Ui.button(ctx, "Add step", Ui.GREEN) {
                val v = ed.text.toString().trim().toIntOrNull() ?: def
                closeDialog()
                onOk(v.coerceIn(lo, hi))
            }))
            card.addView(Ui.full(r, 10))
        }
    }

    private fun promptText() {
        flushTypedText()
        showDialog { card, ctx ->
            card.addView(Ui.label(ctx, "⌨ Type text (supports {reply}, etc.)", 15f, true))
            val ed = Ui.edit(ctx, "", hint = "Type text or {variable}", multi = true)
            card.addView(Ui.full(ed, 8))
            val r = Ui.row(ctx)
            r.addView(Ui.weight(Ui.soft(ctx, "Cancel") { closeDialog() }))
            r.addView(Ui.weight(Ui.button(ctx, "Add step", Ui.GREEN) {
                val t = ed.text.toString()
                closeDialog()
                if (t.isNotEmpty()) {
                    addStep(
                        JSONObject()
                            .put("type", "paste")
                            .put("source", "fixed")
                            .put("text", t)
                            .put("how", "type")
                            .put("name", "Type “${t.replace("\n", " ").take(24)}”")
                    )
                }
            }))
            card.addView(Ui.full(r, 10))
        }
    }

    private fun promptApp() {
        flushTypedText()
        val pm = (appCtx ?: return).packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
        showDialog { card, ctx ->
            card.addView(Ui.label(ctx, "📱 Pick an app to open", 16f, true))
            val list = Ui.col(ctx)
            for ((pkg, label) in apps) {
                val row = TextView(ctx).apply {
                    text = label
                    textSize = 15f
                    setTextColor(0xFF1A1A1A.toInt())
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    val pv = Ui.dp(ctx, 11)
                    val ph = Ui.dp(ctx, 10)
                    setPadding(ph, pv, ph, pv)
                    setOnClickListener {
                        closeDialog()
                        try {
                            val launch = pm.getLaunchIntentForPackage(pkg)
                            if (launch != null) {
                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                ctx.startActivity(launch)
                            }
                        } catch (_: Throwable) {}
                        addStep(
                            JSONObject()
                                .put("type", "app")
                                .put("pkg", pkg)
                                .put("app_label", label)
                                .put("name", "Open $label")
                        )
                    }
                }
                list.addView(row)
                val div = View(ctx).apply { setBackgroundColor(0xFFE0E0E0.toInt()) }
                list.addView(div, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
            }
            val sc = ScrollView(ctx).apply { addView(list) }
            val maxH = minOf(Ui.dp(ctx, 360), ctx.resources.displayMetrics.heightPixels / 2)
            card.addView(sc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxH).apply {
                topMargin = Ui.dp(ctx, 8)
            })
            card.addView(Ui.full(Ui.soft(ctx, "Cancel") { closeDialog() }, 8))
        }
    }

    // ------------------------------------------------------------ stop & save
    fun stop() {
        if (!recording) return
        recording = false
        flushTypedText()
        KPService.onEvent = null
        watcher?.let { main.removeCallbacks(it) }
        watcher = null

        val wm = wmgr
        main.post {
            closeDialog()
            layerView?.let { try { wm?.removeView(it) } catch (_: Throwable) {} }
            barView?.let { try { wm?.removeView(it) } catch (_: Throwable) {} }
            layerView = null; layerLp = null; barView = null; barLp = null; countView = null

            val rawList = steps.toList()
            steps.clear()
            val ctx = appCtx
            if (rawList.isEmpty()) {
                if (ctx != null) Toast.makeText(ctx, "⏺ 0 steps recorded", Toast.LENGTH_SHORT).show()
                Api.activity?.comeBack() ?: ctx?.startActivity(
                    Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
                return@post
            }

            val valid = mutableListOf<JSONObject>()
            for (st in rawList) {
                try { valid.add(K.validateStep(st)) } catch (_: Throwable) {}
            }
            if (valid.isNotEmpty()) {
                synchronized(Proj.lock) {
                    val curList = Proj.list(Proj.steps()).toMutableList()
                    val pos = if (optAfter in curList.indices) optAfter + 1 else curList.size
                    curList.addAll(pos, valid)
                    Proj.seq().put("steps", Proj.array(curList))
                    Proj.save()
                }
                Engine.rev++
            }
            val msg = "⏺ ${valid.size} ${if (valid.size == 1) "step" else "steps"} recorded - check them"
            Engine.status = msg
            if (ctx != null) {
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                Api.activity?.comeBack() ?: ctx.startActivity(
                    Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
            }
        }
    }

    // ------------------------------------------------------------ touch layer
    private class TouchLayer(ctx: Context) : View(ctx) {
        private val pts = mutableListOf<Pair<Float, Float>>()
        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L
        private var maxDist = 0f

        private var ringX = -1f
        private var ringY = -1f
        private var ringAlpha = 0
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = Ui.dp(ctx, 3).toFloat()
            color = 0xFFFF5252.toInt()
        }

        private fun flashRing(x: Float, y: Float) {
            ringX = x
            ringY = y
            ringAlpha = 255
            invalidate()
            main.postDelayed(object : Runnable {
                override fun run() {
                    ringAlpha -= 40
                    if (ringAlpha > 0) {
                        invalidate()
                        main.postDelayed(this, 30L)
                    } else {
                        ringAlpha = 0
                        invalidate()
                    }
                }
            }, 30L)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (ringAlpha > 0 && ringX >= 0f && ringY >= 0f) {
                ringPaint.alpha = ringAlpha
                val rad = Ui.dp(context, 18) + (255 - ringAlpha) * 0.08f
                canvas.drawCircle(ringX, ringY, rad, ringPaint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!recording || replaying || imeVisible || dialogOpen) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    downAt = SystemClock.elapsedRealtime()
                    maxDist = 0f
                    pts.clear()
                    pts.add(downX to downY)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val x = e.rawX
                    val y = e.rawY
                    val d = hypot(x - downX, y - downY)
                    if (d > maxDist) maxDist = d
                    if (pts.size < 100) pts.add(x to y)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val upX = e.rawX
                    val upY = e.rawY
                    val dur = (SystemClock.elapsedRealtime() - downAt).coerceAtLeast(30L)
                    val dEnd = hypot(upX - downX, upY - downY)
                    if (dEnd > maxDist) maxDist = dEnd
                    pts.add(upX to upY)
                    val pathCopy = ArrayList(pts)
                    val x0 = downX
                    val y0 = downY
                    val md = maxDist
                    pts.clear()

                    flushTypedText()
                    flashRing(x0, y0)

                    // Check edge-back swipe 3 times fast to stop recording
                    val sw = resources.displayMetrics.widthPixels
                    val isEdgeBack = md >= 50f &&
                        ((x0 <= 60f && upX - x0 >= 50f) || (x0 >= sw - 60f && x0 - upX >= 50f))
                    if (isEdgeBack) {
                        val now = SystemClock.elapsedRealtime()
                        backTimes.addLast(now)
                        while (backTimes.isNotEmpty() && now - backTimes.first() > 1500L) backTimes.removeFirst()
                        if (backTimes.size >= 3) {
                            stop()
                            return true
                        }
                    }

                    // Classify touch & look up text under finger BEFORE replaying
                    val svc = KPService.inst
                    if (md < MOVE_SLOP_PX) {
                        val isLong = dur >= LONG_PRESS_MS
                        val now = SystemClock.elapsedRealtime()
                        val isDouble = !isLong && steps.isNotEmpty() &&
                            (now - lastTapAt) < DOUBLE_TAP_MS &&
                            hypot(x0 - lastTapX, y0 - lastTapY) < DOUBLE_TAP_PX

                        if (isDouble) {
                            val prev = steps.last()
                            val pt = prev.optString("type")
                            if (pt == "click" || pt == "find") {
                                prev.put("button", "Double")
                                val oldName = prev.optString("name")
                                prev.put("name", oldName.replaceFirst("Tap ", "Double tap "))
                                lastTapAt = 0L
                            }
                        } else {
                            val btn = if (isLong) "Right" else "Left"
                            val verb = if (isLong) "Long press" else "Tap"
                            val found = if (optWords && svc != null) svc.findShortTextAt(x0.toInt(), y0.toInt()) else null
                            if (found != null && found.second == 1) {
                                val kw = found.first
                                addStep(
                                    JSONObject()
                                        .put("type", "find")
                                        .put("keyword", kw)
                                        .put("fmode", "equals")
                                        .put("whole", true)
                                        .put("which", "first")
                                        .put("button", btn)
                                        .put("timeout", 5)
                                        .put("on_yes", "Continue")
                                        .put("on_no", "Stop")
                                        .put("name", "$verb “$kw”")
                                )
                            } else {
                                val xi = x0.toInt()
                                val yi = y0.toInt()
                                addStep(
                                    JSONObject()
                                        .put("type", "click")
                                        .put("x", xi)
                                        .put("y", yi)
                                        .put("button", btn)
                                        .put("name", "$verb $xi,$yi")
                                )
                            }
                            if (!isLong) {
                                lastTapAt = now
                                lastTapX = x0
                                lastTapY = y0
                            } else {
                                lastTapAt = 0L
                            }
                        }
                    } else {
                        val x1 = x0.toInt(); val y1 = y0.toInt()
                        val x2 = upX.toInt(); val y2 = upY.toInt()
                        val dir = if (abs(x2 - x1) > abs(y2 - y1)) {
                            if (x2 >= x1) "right" else "left"
                        } else {
                            if (y2 >= y1) "down" else "up"
                        }
                        addStep(
                            JSONObject()
                                .put("type", "swipe")
                                .put("x", x1)
                                .put("y", y1)
                                .put("x2", x2)
                                .put("y2", y2)
                                .put("ms", dur.coerceIn(50L, 10000L).toInt())
                                .put("name", "Swipe $dir")
                        )
                        lastTapAt = 0L
                    }

                    // Pass the exact gesture through to the phone
                    if (svc != null) {
                        replaying = true
                        updateLayerTouchable()
                        Thread({
                            try { svc.replayGesture(pathCopy, dur) } catch (_: Throwable) {}
                            main.post {
                                replaying = false
                                updateLayerTouchable()
                            }
                        }, "kp rec replay").apply { isDaemon = true; start() }
                    }
                    return true
                }
            }
            return false
        }
    }
}
