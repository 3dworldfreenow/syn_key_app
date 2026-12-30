package com.keypresser.touch

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.random.Random

/** Runs projects like KeyPresser on the PC (same steps, same rules). */
object Engine {
    data class RunReportSpec(val id: String, val title: String, val type: String)

    @Volatile var running = false
    @Volatile var paused = false
    @Volatile var stopFlag = false
    @Volatile var skipStep = false
    @Volatile var nextLoopFlag = false
    @Volatile var gotoStep = -1           // 0-based target index for top-level exec, -1 = none
    @Volatile var status = "Ready"
    @Volatile var now = -1                // step being run (top level)
    @Volatile var rev = 0
    @Volatile var liveStep = ""
    @Volatile var liveDesc = ""
    @Volatile var cd: Triple<Long, Double, String>? = null   // end ms, total, what
    @Volatile var read: JSONObject? = null
    @Volatile var liveVars: Map<String, Any>? = null
    @Volatile var lastVars: Map<String, Any>? = null
    @Volatile var lastAi: JSONObject? = null
    @Volatile var counts = ""
    var logFile: File? = null
    var appCtx: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val picked = HashMap<String, MutableList<Pair<Int, Int>>>()   // Find "random" memory
    @Volatile var startedAt = 0.0
    var onStart: (() -> Unit)? = null
    var onDone: ((String) -> Unit)? = null
    var onStepPic: ((label: String, ok: Boolean, project: String) -> Unit)? = null
    var onRunReport: ((JSONObject) -> Unit)? = null

    fun log(s: String) {
        val f = logFile ?: return
        try { f.appendText("%.3f %s\n".format(System.currentTimeMillis() / 1000.0, s)) } catch (_: Exception) {}
    }

    fun start(
        ctx: Context,
        only: JSONObject? = null,
        test: Boolean = false,
        delay: Int? = null,
        report: RunReportSpec? = null
    ) {
        if (running) return
        appCtx = ctx.applicationContext
        if (!test) Sched.cancel(ctx.applicationContext, quiet = true)
        stopFlag = false; paused = false; skipStep = false; nextLoopFlag = false; gotoStep = -1
        running = true; startedAt = System.currentTimeMillis() / 1000.0
        read = null; liveStep = ""; liveDesc = ""; cd = null; rev++
        Sched.acquireWakeLock(ctx.applicationContext)
        main.post { Api.activity?.refreshKeepScreenOn() }
        Thread({ Run(ctx.applicationContext, only, test, delay, report).go() }, "KeyPresser run").start()
    }

    fun stop() { stopFlag = true; paused = false; skipStep = false; nextLoopFlag = false; gotoStep = -1 }
    fun togglePause() { if (running) { paused = !paused; rev++ } }
    fun skipCurrentStep() { if (running) { skipStep = true; paused = false } }
    fun jumpNextLoop() { if (running) { nextLoopFlag = true; skipStep = true; paused = false } }
    fun jumpToStep(oneBased: Int) { if (running && oneBased >= 1) { gotoStep = oneBased - 1; skipStep = true; paused = false } }

    fun gemini(key: String?, path: String, body: JSONObject?): JSONObject {
        val k = (key ?: Store.settings.optString("gemini_key")).trim()
        if (k.isEmpty()) throw RuntimeException("no Gemini key - tap 🔑 Gemini key in the AI step")
        val base = Store.settings.optString("gemini_base", "https://generativelanguage.googleapis.com")
        val c = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 60000
        c.setRequestProperty("x-goog-api-key", k)
        c.setRequestProperty("Content-Type", "application/json")
        if (body != null) { c.requestMethod = "POST"; c.doOutput = true; c.outputStream.use { it.write(body.toString().toByteArray()) } }
        val code = try { c.responseCode } catch (e: Exception) { throw RuntimeException("no connection to Gemini (${e.message})") }
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        if (code !in 200..299) {
            val msg = try { JSONObject(txt).optJSONObject("error")?.optString("message") ?: "" } catch (e: Exception) { "" }
            throw RuntimeException("Gemini error $code: ${msg.ifEmpty { txt.take(120) }}")
        }
        return JSONObject(txt)
    }

    fun aiGenerate(prompt: String, model0: String?): String {
        var model = (model0 ?: "").trim().ifEmpty { K.AI_DEFAULT_MODEL }
        if (model.startsWith("models/")) model = model.substring(7)
        val d = gemini(null, "/v1beta/models/$model:generateContent", JSONObject().put("contents",
            JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", prompt))))))
        val c = d.optJSONArray("candidates")
        if (c == null || c.length() == 0) throw RuntimeException("Gemini gave no answer")
        val parts = c.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val out = StringBuilder()
        for (i in 0 until parts.length()) { val p = parts.getJSONObject(i); if (!p.optBoolean("thought")) out.append(p.optString("text")) }
        val t = out.toString().trim()
        if (t.isEmpty()) throw RuntimeException("Gemini gave an empty answer")
        return t
    }

    fun aiReply(text: String, prompt0: String?, minWords: Int, model: String?): String {
        var full = (prompt0 ?: "").ifBlank { K.AI_DEFAULT_PROMPT }.replace("{min}", minWords.toString())
        full = if (full.contains("{text}")) full.replace("{text}", text) else "$full\n\n$text"
        var out = aiGenerate(full, model)
        if (out.split(Regex("\\s+")).size < minWords)
            out = aiGenerate("$full\n\n(Your last answer was too short. Use at least $minWords words.)", model)
        return out
    }

    fun models(key: String?): List<String> {
        val d = gemini(key, "/v1beta/models?pageSize=200", null)
        val a = d.optJSONArray("models") ?: JSONArray()
        return (0 until a.length()).map { a.getJSONObject(it) }
            .filter { (it.optJSONArray("supportedGenerationMethods")?.toString() ?: "").contains("generateContent") }
            .map { it.optString("name").removePrefix("models/") }
    }

    // ------------------------------------------------------------ one run
    private class Ctx(val seqs: JSONArray, var cur: Int, val test: Boolean, val report: RunReportSpec?) {
        val vars = HashMap<String, Any>()
        val raw = HashMap<String, String>()
        val aiErrs = HashMap<String, String>()
        val knownVars = HashSet<String>()
        val did = mutableListOf<String>()
        val reads = mutableListOf<JSONObject>()
        var startVars: Map<String, String> = emptyMap()
        var loop = 1; var total = "∞"; var sname = ""
        var stopReason = ""; var depth = 0
        val n = HashMap<String, Int>()
        var acct: JSONObject? = null
        var label = ""
    }

    private fun collectProducedVars(steps: JSONArray?, out: MutableSet<String>) {
        if (steps == null) return
        for (i in 0 until steps.length()) {
            val st = steps.optJSONObject(i) ?: continue
            when (st.optString("type")) {
                "ai" -> out += st.optString("save_as", "reply").ifBlank { "reply" }
                "read" -> st.optString("save_as").takeIf { it.isNotBlank() }?.let { out += it }
                "count" -> out += st.optString("save_as", "count").ifBlank { "count" }
                "set" -> st.optString("var").takeIf { it.isNotBlank() }?.let { out += it }
                "group" -> collectProducedVars(st.optJSONArray("steps"), out)
            }
            for (side in listOf("yes_set", "no_set")) {
                st.optJSONObject(side)?.optString("var")?.takeIf { it.isNotBlank() }?.let { out += it }
            }
        }
    }

    private class Halt : Exception()

    private class Run(
        val ctx: Context,
        val only: JSONObject?,
        val test: Boolean,
        val delay0: Int?,
        val report: RunReportSpec?
    ) {
        private var curCtx: Ctx? = null
        fun svc(): KPService? = KPService.inst

        fun status(s: String) {
            status = s; rev++
            val c = curCtx
            if (c?.report != null && s.isNotBlank() && c.did.size < 200) {
                if (c.did.lastOrNull() != s) c.did += s
            }
        }

        private fun addRead(c: Ctx, text: String, ok: Boolean, src: String, rule: String, action: String) {
            read = JSONObject().put("text", text.take(240)).put("ok", ok).put("action", action)
            if (c.report != null && c.reads.size < 100) {
                c.reads += JSONObject()
                    .put("text", text.take(500))
                    .put("ok", ok)
                    .put("src", src)
                    .put("rule", rule)
                    .put("action", action)
            }
        }

        fun gate() { while (paused && !stopFlag && !skipStep) Thread.sleep(50) }

        /** Wait that freezes while paused and shows a countdown. */
        fun waitSec(sec: Double, what: String) {
            var left = sec
            var last = SystemClock.uptimeMillis()
            while (left > 0 && !stopFlag && !skipStep) {
                cd = Triple(System.currentTimeMillis() + (left * 1000).toLong(), sec, (if (paused) "⏸ paused · " else "") + what)
                Thread.sleep(40)
                val t = SystemClock.uptimeMillis()
                if (!paused) left -= (t - last) / 1000.0
                last = t
            }
            cd = null
        }

        fun rnd(a: Double, b: Double): Double {
            val lo = minOf(a, b); val hi = maxOf(a, b)
            return if (hi <= lo) lo else Random.nextDouble(lo, hi)
        }

        fun go() {
            val sv = Proj.data
            val seqs = if (only != null) JSONArray().put(only) else JSONArray(sv.getJSONArray("seqs").toString())
            val c = Ctx(seqs, if (only != null) 0 else Proj.cur(), test, report)
            curCtx = c
            // Gather all variable names produced anywhere in the project (and only-step)
            val allSeqs = sv.optJSONArray("seqs")
            if (allSeqs != null) {
                for (i in 0 until allSeqs.length()) {
                    collectProducedVars(allSeqs.optJSONObject(i)?.optJSONArray("steps"), c.knownVars)
                }
            }
            if (only != null) collectProducedVars(only.optJSONArray("steps"), c.knownVars)

            for ((k, v) in Proj.rawVars()) {
                c.raw[k] = v
                val vals = K.varValues(v)
                c.vars[k] = K.varNum(vals.firstOrNull() ?: "")
            }
            c.startVars = c.vars.mapValues { K.fmt(it.value) }
            liveVars = HashMap(c.vars)
            val t0 = SystemClock.elapsedRealtime()
            var reason = ""
            try {
                onStart?.let { main.post(it) }
                val delay = delay0 ?: Store.settings.optString("delay", "3").toIntOrNull() ?: 3
                if (delay > 0 && (!test || report != null)) waitSec(delay.toDouble(), "starting in")
                if (svc() == null) { status("✖ Turn on Accessibility for KeyPresser first"); reason = "no accessibility" }
                else runSeqs(c)
                reason = c.stopReason.ifEmpty { if (stopFlag) "stopped" else reason }
            } catch (e: Throwable) {
                reason = "error: ${e.message}"
                log("error ${e.message}")
            } finally {
                val summary = if (reason.isEmpty()) "✔ Done · ${counts}" else "■ ${reason}"
                log(if (reason.isEmpty() || reason == "done") "done" else "stopped $reason")
                status(summary)
                lastVars = HashMap(c.vars)
                val took = (SystemClock.elapsedRealtime() - t0) / 1000.0
                running = false; paused = false; skipStep = false; nextLoopFlag = false; gotoStep = -1
                now = -1; cd = null; liveVars = null; rev++
                Sched.releaseWakeLock()
                main.post { Api.activity?.refreshKeepScreenOn() }
                onDone?.let { f -> main.post { f(summary) } }
                if (report != null && onRunReport != null) {
                    val changed = JSONArray()
                    val allKeys = (c.startVars.keys + c.vars.keys).distinct().sorted()
                    for (k in allKeys) {
                        val oldV = c.startVars[k] ?: ""
                        val newV = if (c.vars.containsKey(k)) K.fmt(c.vars[k]) else ""
                        if (oldV != newV) {
                            changed.put(JSONObject().put("name", k).put("old", oldV).put("new", newV))
                        }
                    }
                    val picBytes = try { Remote.picture(960, 55)?.first } catch (_: Throwable) { null }
                    val picB64 = if (picBytes != null) Base64.encodeToString(picBytes, Base64.NO_WRAP) else ""
                    val rep = JSONObject()
                        .put("id", report.id)
                        .put("title", report.title)
                        .put("type", report.type)
                        .put("did", JSONArray(c.did))
                        .put("reads", JSONArray(c.reads))
                        .put("changed", changed)
                        .put("end", summary)
                        .put("ok", reason.isEmpty())
                        .put("took", Math.round(took * 100.0) / 100.0)
                        .put("pic", picB64)
                    try { onRunReport?.invoke(rep) } catch (_: Throwable) {}
                }
            }
        }

        fun runSeqs(c: Ctx) {
            var guard = 0
            while (!stopFlag) {
                val q = c.seqs.getJSONObject(c.cur)
                c.sname = q.optString("name", "Sequence ${c.cur + 1}")
                val loops = K.fnum(q.opt("loops"), 1.0).toInt()
                c.total = if (loops <= 0) "∞" else loops.toString()
                log("seq 0 0 start ${c.sname}")
                var lp = 1
                var jump: Int? = null
                while (!stopFlag && (loops <= 0 || lp <= loops)) {
                    c.loop = lp; c.vars["loop"] = lp.toDouble()
                    picked.clear()
                    val r = exec(q.optJSONArray("steps") ?: JSONArray(), c, "")
                    if (r is Pair<*, *>) { jump = r.second as Int; break }
                    if (r == "stop") return
                    lp++
                }
                if (stopFlag) return
                if (jump != null) { c.cur = jump; if (++guard > 1000) return; continue }
                when (q.optString("then", "stop")) {
                    "next" -> if (c.cur + 1 < c.seqs.length()) { c.cur++; continue } else return
                    "goto" -> {
                        val j = (0 until c.seqs.length()).firstOrNull { c.seqs.getJSONObject(it).optString("name") == q.optString("then_seq") }
                        if (j != null && ++guard < 1000) { c.cur = j; continue } else return
                    }
                    "project" -> if (!c.test) { openProject(c, q.optString("then_project")); return }
                    else -> return
                }
                return
            }
        }

        fun openProject(c: Ctx, name: String) {
            if (Store.read(name) == null) { c.stopReason = "project “$name” not found"; return }
            log("seq 0 0 project $name")
            main.post {
                Proj.open(name)
                rev++
                Handler(Looper.getMainLooper()).postDelayed({ start(ctx) }, 600)
            }
            c.stopReason = ""
        }

        fun halt(c: Ctx, why: String): String { c.stopReason = why; stopFlag = true; return "stop" }

        /** Returns null (finished), "nextloop", "stop" or Pair("seq", index). */
        fun exec(steps: JSONArray, c: Ctx, prefix: String): Any? {
            var i = 0
            while (i < steps.length() && !stopFlag) {
                val orig = steps.getJSONObject(i)
                val st = K.resolveVars(orig, c.vars)
                val pid = System.identityHashCode(orig).toString()
                var nxt = i + 1
                val sid = "$prefix${i + 1}"
                if (!c.test && prefix.isEmpty()) { now = i; rev++ }
                if (st.optString("run") == "once" && c.loop > 1) { i = nxt; continue }
                val nm = st.optString("name")
                val label = "${c.sname} · loop ${c.loop}/${c.total} · step $sid" + (if (nm.isNotEmpty()) " · $nm" else "")
                c.label = label
                status(label)
                liveStep = "📂 ${c.sname}  ·  Loop ${c.loop}/${c.total}  ·  Step $sid" + (if (nm.isNotEmpty()) "  ·  $nm" else "")
                liveDesc = K.describe(st)
                val t = st.optString("type")
                val times = if (st.optString("times_expr").isNotEmpty()) {
                    try { maxOf(0, floor(Formula.eval(st.optString("times_expr"), c.vars)).toInt()) }
                    catch (e: Exception) { return halt(c, "step $sid: ${e.message}") }
                } else maxOf(1, st.optInt("times", 1))
                var sig: Any? = null
                var spent = 0.0
                var stepOk = true
                gate()
                if (nextLoopFlag) { nextLoopFlag = false; skipStep = false; return "nextloop" }
                if (gotoStep >= 0 && prefix.isEmpty()) {
                    val dest = gotoStep.coerceIn(0, steps.length() - 1)
                    gotoStep = -1; skipStep = false; i = dest; continue
                }
                if (skipStep) { skipStep = false; i = nxt; continue }
                when (t) {
                    "click", "key", "swipe" -> for (k in 0 until times) {
                        if (stopFlag || skipStep) break
                        gate()
                        when (t) {
                            "click" -> {
                                val kind = when (st.optString("button", "Left")) { "Right" -> "Long press"; "Double" -> "Double tap"; else -> "Tap" }
                                svc()?.tap(st.optInt("x").toFloat(), st.optInt("y").toFloat(), kind)
                                log("seq ${c.loop} $sid click ${st.optInt("x")} ${st.optInt("y")}")
                                bump(c, "tap")
                            }
                            "swipe" -> {
                                svc()?.swipe(st.optInt("x").toFloat(), st.optInt("y").toFloat(),
                                    st.optInt("x2").toFloat(), st.optInt("y2").toFloat(), st.optLong("ms", 300))
                                log("seq ${c.loop} $sid swipe"); bump(c, "swipe")
                            }
                            else -> {
                                val ok = pressKey(st.optString("key"))
                                log("seq ${c.loop} $sid key ${st.optString("key")}" + (if (!ok) " fail" else ""))
                                if (!ok) status("$label · ✖ “${st.optString("key")}” can't be pressed on Android")
                                bump(c, "key")
                            }
                        }
                        if (k < times - 1) waitSec(rnd(st.optDouble("tmin", 0.0), st.optDouble("tmax", 0.0)), "gap")
                    }
                    "wait" -> {}
                    "app" -> {
                        val pkg = st.optString("pkg")
                        val it = ctx.packageManager.getLaunchIntentForPackage(pkg)
                        if (it == null) { log("seq ${c.loop} $sid app missing $pkg"); status("$label · ✖ app not installed: $pkg") }
                        else { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(it); log("seq ${c.loop} $sid app ok $pkg") }
                        bump(c, "app")
                    }
                    "link" -> {
                        var url = st.optString("url")
                        val acc = c.acct
                        if (acc != null) url = K.setGmailAccount(url, acc.optString("gmail")).replace("{account}", acc.optString("gmail"))
                        val b = st.optString("browser")
                        val pkg = when { b.equals("Chrome", true) -> "com.android.chrome"; b.contains(".") -> b; else -> st.optString("pkg") }
                        val it = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (pkg.isNotEmpty()) it.setPackage(pkg)
                        var ok = try { ctx.startActivity(it); true } catch (e: ActivityNotFoundException) { false }
                        if (!ok && pkg.isNotEmpty()) { it.setPackage(null); ok = try { ctx.startActivity(it); true } catch (e: Exception) { false } }
                        log("seq ${c.loop} $sid link ${if (ok) "ok" else "fail"} $url")
                        bump(c, "link")
                    }
                    "paste" -> {
                        var out: String? = null; var why = ""; var rtext = ""
                        if (st.optString("source") == "ocr") {
                            rtext = areaText(st)
                            val mode = st.optString("pmode", "contains")
                            val pairs = st.optJSONArray("pairs") ?: JSONArray()
                            var hit: JSONObject? = null
                            for (k in 0 until pairs.length()) { val p = pairs.getJSONObject(k); if (K.pairMatches(mode, p.optString("find"), rtext)) { hit = p; break } }
                            when {
                                hit != null -> out = hit.optString("paste")
                                st.optString("nomatch") == "stop" -> why = "no pair matched → stop"
                                st.optString("nomatch") == "skip" -> why = "no pair matched → skip"
                                else -> out = st.optString("default")
                            }
                            read = JSONObject().put("text", rtext.take(240)).put("ok", hit != null).put("action", if (out != null) "paste" else why)
                        } else out = st.optString("text")
                        if (out != null) {
                            out = K.fillText(out, rtext, c.vars)
                            val missing = K.placeholders(out).firstOrNull { it in c.knownVars || it in c.aiErrs }
                            if (missing != null) {
                                val reason = c.aiErrs[missing] ?: "no value yet"
                                val msg = "step $sid: {$missing} has no text yet, so nothing was pasted - the 🤖 AI step before made no reply ($reason)"
                                stepOk = false
                                addRead(c, msg, false, "paste", "{$missing}", "stop")
                                onStepPic?.invoke(c.label, false, Proj.name)
                                return halt(c, msg)
                            }
                            if (st.optBoolean("click_first")) { svc()?.tap(st.optInt("cx").toFloat(), st.optInt("cy").toFloat()); Thread.sleep(300) }
                            val ok = if (st.optString("how", "paste") == "type") svc()?.typeText(out, true, st.optBoolean("enter")) ?: false
                                else svc()?.paste(out, st.optBoolean("enter")) ?: false
                            stepOk = ok
                            log("seq ${c.loop} $sid paste ${if (ok) "ok" else "fail"} ${out.length}")
                            if (!ok) status("$label · ✖ no text box to paste into")
                        } else if (why.endsWith("stop")) {
                            stepOk = false
                            onStepPic?.invoke(c.label, false, Proj.name)
                            return halt(c, why)
                        }
                        bump(c, "paste")
                    }
                    "read" -> {
                        val limit = st.optDouble("timeout", 0.0)
                        val end = SystemClock.uptimeMillis() + (limit * 1000).toLong()
                        var text: String; var ok: Boolean
                        while (true) {
                            gate(); text = areaText(st); ok = K.textMatches(st, text)
                            if (ok || SystemClock.uptimeMillis() >= end || stopFlag || skipStep) break
                            waitSec(0.7, "reading")
                        }
                        val sv = st.optString("save_as")
                        if (sv.isNotEmpty()) K.numberFrom(st, text)?.let { c.vars[sv] = it; liveVars = HashMap(c.vars) }
                        stepOk = ok
                        log("seq ${c.loop} $sid read ${if (ok) "match" else "nomatch"}")
                        val rule = "${st.optString("mmode", "contains")} ${st.optString("pattern")}".trim()
                        addRead(c, text, ok, "read", rule, K.actionText(st, ok))
                        bump(c, "read")
                        if (!skipStep) { val r = branch(st, ok, c, steps, nxt, "Read"); if (r.first != null) { onStepPic?.invoke(c.label, ok, Proj.name); return r.first }; sig = r.second; nxt = r.third }
                    }
                    "find" -> {
                        val limit = st.optDouble("timeout", 0.0)
                        val end = SystemClock.uptimeMillis() + (limit * 1000).toLong()
                        val isPic = st.optString("look") == "picture"
                        var ms: List<KPService.Hit> = emptyList()
                        var target: KPService.Hit? = null
                        var picErr = ""
                        if (isPic) {
                            if (Build.VERSION.SDK_INT < 30) {
                                picErr = "picture find needs Android 11 or newer"
                                status("$label · ✖ $picErr")
                            } else {
                                val tpl = try {
                                    val bytes = Base64.decode(st.optString("img"), Base64.DEFAULT)
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                } catch (_: Throwable) { null }
                                if (tpl == null) {
                                    picErr = "invalid picture in Find step"
                                    status("$label · ✖ $picErr")
                                } else {
                                    val conf = K.fnum(st.opt("conf"), 85.0).toInt().coerceIn(50, 100)
                                    val multi = st.optBoolean("scales", false)
                                    val box = area(st)
                                    try {
                                        while (true) {
                                            gate()
                                            val shotBm = takeBitmap(svc())
                                            if (shotBm != null) {
                                                ms = try { PicMatch.find(shotBm, tpl, conf, multi, box) } finally { shotBm.recycle() }
                                            } else {
                                                ms = emptyList()
                                            }
                                            target = choose(ms, st, pid)
                                            if (target != null || SystemClock.uptimeMillis() >= end || stopFlag || skipStep) break
                                            waitSec(0.7, "looking for picture")
                                        }
                                    } finally { tpl.recycle() }
                                }
                            }
                        } else {
                            while (true) {
                                gate()
                                ms = hits(st, st.optString("fmode", "contains"), st.optString("keyword"))
                                target = choose(ms, st, pid)
                                if (target != null || SystemClock.uptimeMillis() >= end || stopFlag || skipStep) break
                                waitSec(0.7, "looking for “${st.optString("keyword")}”")
                            }
                        }
                        var ok: Boolean? = target != null
                        val ch = K.fnum(st.opt("chance"), 100.0)
                        if (ok == true && ch < 100 && Random.nextDouble(0.0, 100.0) >= ch) {
                            log("seq ${c.loop} $sid find skip ${K.fmt(ch)}")
                            status("$label · ✔ found · 🎲 not tapped this time (${K.fmt(ch)}% chance) → next step")
                            ok = null
                        }
                        val btn = st.optString("button", "Left")
                        if (ok == true) {
                            val r = target!!.rect
                            val x = r.centerX() + st.optInt("dx"); val y = r.centerY() + st.optInt("dy")
                            if (btn != "None") {
                                val kind = when (btn) { "Right" -> "Long press"; "Double" -> "Double tap"; else -> "Tap" }
                                svc()?.tap(x.toFloat(), y.toFloat(), kind)
                            }
                            picked.getOrPut(pid) { mutableListOf() }.add(x to y)
                            log("seq ${c.loop} $sid find found $x $y ${target.text}" + (if (btn == "None") " (no tap)" else ""))
                        } else if (ok == false) log("seq ${c.loop} $sid find none")
                        stepOk = ok != false
                        val resTxt = if (picErr.isNotEmpty()) "✖ $picErr"
                        else "${ms.size} found" + (target?.let { " · “${it.text.take(60)}”" } ?: "")
                        val actTxt = if (ok == null) "next step" else K.actionText(st, ok)
                        val rule = if (isPic) "picture ${K.fnum(st.opt("conf"), 85.0).toInt()}%"
                        else "${st.optString("fmode", "contains")} ${st.optString("keyword")}" +
                            (if (st.optString("not_kw").isNotBlank()) " -${st.optString("not_kw")}" else "")
                        addRead(c, resTxt, ok != false, if (isPic) "find_pic" else "find", rule, actTxt)
                        bump(c, "find")
                        if (ok != null && !skipStep) { val r = branch(st, ok, c, steps, nxt, "Find"); if (r.first != null) { onStepPic?.invoke(c.label, ok, Proj.name); return r.first }; sig = r.second; nxt = r.third }
                    }
                    "count" -> {
                        val name = st.optString("save_as", "count")
                        val limit = st.optDouble("timeout", 0.0)
                        val end = SystemClock.uptimeMillis() + (limit * 1000).toLong()
                        var value: Double? = null
                        while (!stopFlag) {
                            gate()
                            value = if (st.optString("by") == "read") K.numberFrom(
                                if (st.optString("keyword").isNotEmpty()) JSONObject().put("mmode", "regex").put("pattern", st.optString("keyword")) else JSONObject(),
                                areaText(st)) else hits(st, st.optString("fmode", "contains"), st.optString("keyword")).size.toDouble()
                            if (value != null && (st.optString("by") == "read" || value > 0 || SystemClock.uptimeMillis() >= end)) break
                            if (SystemClock.uptimeMillis() >= end) break
                            waitSec(0.7, "looking for “${st.optString("keyword")}”")
                        }
                        if (value != null) { c.vars[name] = value; liveVars = HashMap(c.vars) }
                        log("seq ${c.loop} $sid count $name ${if (value != null) K.fmt(value) else "none"}")
                        if (stopFlag) return "stop"
                        val use = st.optString("use", "save")
                        if ((use == "step" || use == "seq") && value != null) {
                            val n = try { maxOf(0, floor(Formula.eval(st.optString("use_n").ifEmpty { name }, c.vars)).toInt()) }
                                catch (e: Exception) { return halt(c, "step $sid: ${e.message}") }
                            if (use == "step") {
                                val j = st.optInt("use_step", 1) - 1
                                if (j !in 0 until steps.length() || j == i) return halt(c, "step $sid: step ${j + 1} can't be used")
                                for (k in 0 until n) {
                                    if (stopFlag) break
                                    status("$label · running step ${j + 1} (${k + 1}/$n)")
                                    val sub = exec(JSONArray().put(steps.getJSONObject(j)), c, "$prefix${j + 1}/")
                                    if (sub == "stop" || sub is Pair<*, *>) return sub
                                }
                            } else {
                                val jj = seqIndex(c, st.optString("use_seq")) ?: return halt(c, "sequence not found")
                                for (k in 0 until n) { if (stopFlag) break; val sub = callSeq(jj, c); if (sub != null) return sub }
                            }
                        }
                        val op = st.optString("op", "any")
                        val ok = value != null && (op == "any" || K.ifCheck(value, op, st.opt("num")))
                        stepOk = ok
                        addRead(c, "$name = ${K.fmt(value)}", ok, "count", st.optString("keyword"), K.actionText(st, ok))
                        if (!skipStep) { val r = branch(st, ok, c, steps, nxt, "Count"); if (r.first != null) { onStepPic?.invoke(c.label, ok, Proj.name); return r.first }; sig = r.second; nxt = r.third }
                    }
                    "group" -> {
                        var accs: List<JSONObject?> = st.optJSONArray("accounts")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                            ?.ifEmpty { null } ?: listOf(null)
                        val gch = K.fnum(st.opt("chance"), 100.0)
                        if (gch < 100 && Random.nextDouble(0.0, 100.0) >= gch) {
                            accs = emptyList()
                            log("seq ${c.loop} $sid group skip ${K.fmt(gch)}")
                            status("$label · 🎲 group skipped this time (${K.fmt(gch)}% chance) → next step")
                        }
                        val prev = c.acct
                        loop@ for ((ai, acc) in accs.withIndex()) {
                            if (stopFlag || sig != null) break
                            if (acc != null) { c.acct = acc; status("$label · 👥 account ${ai + 1}/${accs.size}") }
                            val fe = st.optString("foreach")
                            val vals: List<String?> = if (fe.isNotEmpty() && c.raw.containsKey(fe)) K.varValues(c.raw[fe]) else listOf(null)
                            val old = c.vars[fe]
                            for ((vi, v) in vals.withIndex()) {
                                if (stopFlag || sig != null) break
                                if (v != null) {
                                    c.vars[fe] = K.varNum(v); c.vars["index"] = (vi + 1).toDouble()
                                    liveVars = HashMap(c.vars)
                                    log("seq ${c.loop} $sid foreach $fe=$v ${vi + 1}/${vals.size}")
                                    if (vi > 0) waitSec(rnd(st.optDouble("tmin", 0.0), st.optDouble("tmax", 0.0)), "gap before $fe = $v")
                                }
                                for (k in 0 until times) {
                                    if (stopFlag) break
                                    c.vars["rep"] = (k + 1).toDouble()
                                    log("seq ${c.loop} $sid group ${k + 1}/$times")
                                    sig = exec(st.optJSONArray("steps") ?: JSONArray(), c, "$sid.")
                                    if (sig != null) break
                                    if (k < times - 1) waitSec(rnd(st.optDouble("tmin", 0.0), st.optDouble("tmax", 0.0)), "gap before repeat ${k + 2}")
                                }
                            }
                            if (fe.isNotEmpty() && vals != listOf<String?>(null)) { if (old == null) c.vars.remove(fe) else c.vars[fe] = old }
                        }
                        c.acct = prev
                    }
                    "set" -> {
                        val nm2 = st.optString("var")
                        val rawV = orig.optString("value")
                        val vin = if (st.optString("op_set", "=") == "=") st.optString("value") else rawV
                        try {
                            val nv = K.setVarValue(st.optString("op_set", "="), vin, c.vars[nm2] ?: 0.0, c.vars)
                            c.vars[nm2] = nv
                            if (K.varValues(c.raw[nm2] ?: "").size < 2) c.raw[nm2] = K.fmt(nv)
                            liveVars = HashMap(c.vars)
                            log("seq ${c.loop} $sid set $nm2=${K.fmt(nv)}")
                            status("$label · 🧮 $nm2 = ${K.fmt(nv)}")
                            if (st.optBoolean("keep") && !c.test) keepVar(nm2, nv)
                        } catch (e: Exception) { log("seq ${c.loop} $sid set $nm2 error ${e.message}"); status("$label · ✖ ${e.message}") }
                    }
                    "if" -> {
                        var nm2 = st.optString("var"); var cur: Any = c.vars[nm2] ?: ""
                        val ok = if (st.optString("op") == K.IF_CHANCE) {
                            nm2 = "🎲"; cur = "${st.optString("value")}%"
                            Random.nextDouble(0.0, 100.0) < K.fnum(st.opt("value"), 50.0)
                        } else K.ifCheck(cur, st.optString("op", "="), st.optString("value"))
                        log("seq ${c.loop} $sid if $nm2=${K.fmt(cur)} ${st.optString("op")} ${st.optString("value")} ${if (ok) "yes" else "no"}")
                        val r = branch(st, ok, c, steps, nxt, "If"); if (r.first != null) return r.first; sig = r.second; nxt = r.third
                    }
                    "ai" -> {
                        val rmode = if (st.has("ready") || st.has("ready_default")) st.optString("ready_mode", "fallback") else ""
                        status("$label · 🤖 reading" + (if (rmode == "only") "" else " & asking Gemini") + "…")
                        var out = ""; var err = ""; var how = "Gemini"; var text: String? = null
                        try {
                            text = when (st.optString("ai_src", "box")) {
                                "text" -> K.fillText(st.optString("ai_text", "{read}"), "", c.vars)
                                "whole" -> svc()?.screenText() ?: ""
                                else -> areaText(st)
                            }
                            if (rmode == "first" || rmode == "only") {
                                val p = K.readyPick(st, text); out = p.first; how = p.second
                                if (out.isEmpty() && rmode == "only") err = "no ready reply matched"
                            }
                            if (out.isEmpty() && rmode != "only") {
                                how = "Gemini"
                                out = aiReply(text, st.optString("prompt"), st.optInt("min_words", 10), st.optString("model"))
                            }
                        } catch (e: Exception) { err = e.message ?: "error" }
                        if (out.isEmpty() && rmode == "fallback" && text != null) {
                            val p = K.readyPick(st, text); out = p.first; how = p.second
                            if (out.isNotEmpty()) log("seq ${c.loop} $sid ai failed ($err) - using $how")
                        }
                        val ok = out.isNotEmpty()
                        val nm2 = st.optString("save_as", "reply")
                        if (ok) {
                            c.vars[nm2] = out; c.raw[nm2] = out; c.aiErrs.remove(nm2)
                            log("seq ${c.loop} $sid ai ok $nm2 ${out.split(Regex("\\s+")).size} words ($how)")
                        } else {
                            c.vars.remove(nm2); c.raw.remove(nm2)
                            c.aiErrs[nm2] = err.ifEmpty { "no reply" }
                            log("seq ${c.loop} $sid ai fail $err")
                        }
                        liveVars = HashMap(c.vars)
                        lastAi = JSONObject()
                            .put("text", out.take(8000))
                            .put("ok", ok)
                            .put("var", nm2)
                            .put("how", how)
                            .put("err", err)
                            .put("mail", (text ?: "").take(3000))
                            .put("time", System.currentTimeMillis() / 1000.0)
                        stepOk = ok
                        addRead(
                            c,
                            if (ok) "${if (how == "Gemini") "🤖" else "💬"} ${out.take(120)}" else "✖ $err",
                            ok,
                            "ai",
                            how,
                            K.actionText(st, ok)
                        )
                        val r = branch(st, ok, c, steps, nxt, "AI"); if (r.first != null) { onStepPic?.invoke(c.label, ok, Proj.name); return r.first }; sig = r.second; nxt = r.third
                    }
                    "airplane" -> {
                        val secs = K.fnum(st.opt("secs"), 20.0).toInt().coerceIn(1, 600)
                        val wn = K.fnum(st.opt("wait_net"), 60.0).toInt().coerceIn(0, 600)
                        val s = svc()
                        val (ok, msg) = if (s == null) {
                            false to "Accessibility is off for KeyPresser on the phone"
                        } else {
                            s.airplaneCycle(
                                secs = secs,
                                waitNet = wn,
                                isStopped = { stopFlag || skipStep },
                                onStatus = { stMsg -> status(stMsg) }
                            )
                        }
                        status(msg)
                        stepOk = ok
                        log("seq ${c.loop} $sid airplane ${if (ok) "ok" else "fail"} $msg")
                        addRead(
                            c,
                            msg,
                            ok,
                            "airplane",
                            "on ${secs}s / net ${wn}s",
                            if (ok) "continue" else st.optString("on_no", "Continue").lowercase()
                        )
                        if (!ok && st.optString("on_no", "Continue") == "Stop") {
                            c.stopReason = msg
                            onStepPic?.invoke(c.label, false, Proj.name)
                            return "stop"
                        }
                        Remote.poke()
                    }
                }
                updateCounts(c)
                if (stopFlag) return "stop"
                onStepPic?.invoke(c.label, stepOk, Proj.name)
                if (nextLoopFlag) { nextLoopFlag = false; skipStep = false; return "nextloop" }
                if (gotoStep >= 0 && prefix.isEmpty()) {
                    val dest = gotoStep.coerceIn(0, steps.length() - 1)
                    gotoStep = -1; skipStep = false; i = dest; continue
                }
                if (skipStep) { skipStep = false; i = nxt; continue }
                val wait = rnd(st.optDouble("amin", 0.0), st.optDouble("amax", 0.0)) - spent
                if (wait > 0 && sig == null) waitSec(wait, "wait before next step")
                if (nextLoopFlag) { nextLoopFlag = false; skipStep = false; return "nextloop" }
                if (gotoStep >= 0 && prefix.isEmpty()) {
                    val dest = gotoStep.coerceIn(0, steps.length() - 1)
                    gotoStep = -1; skipStep = false; i = dest; continue
                }
                if (skipStep) { skipStep = false }
                if (sig != null) return sig
                i = nxt
            }
            return if (stopFlag) "stop" else null
        }

        fun bump(c: Ctx, k: String) { c.n[k] = (c.n[k] ?: 0) + 1 }

        fun updateCounts(c: Ctx) {
            counts = c.n.entries.joinToString(" · ") { "${it.key} ${it.value}" }
        }

        fun keepVar(name: String, v: Any) {
            val pv = Proj.pvars()
            if (pv.has(name)) { pv.put(name, K.fmt(v)); Proj.save() }
            else { Proj.gvars().put(name, K.fmt(v)); Store.saveSettings() }
        }

        fun seqIndex(c: Ctx, name: String): Int? =
            (0 until c.seqs.length()).firstOrNull { c.seqs.getJSONObject(it).optString("name") == name }

        fun callSeq(j: Int, c: Ctx): Any? {
            if (c.depth > 8) return halt(c, "sequences call each other too deep")
            val saved = Triple(c.cur, c.sname, c.loop)
            c.depth++; c.cur = j
            val q = c.seqs.getJSONObject(j)
            c.sname = q.optString("name")
            val r = exec(q.optJSONArray("steps") ?: JSONArray(), c, "${c.sname}:")
            c.depth--; c.cur = saved.first; c.sname = saved.second; c.loop = saved.third
            return if (r == "stop" || r is Pair<*, *>) r else null
        }

        /** Apply a yes / no result: Triple(return now, signal, next index). */
        fun branch(st: JSONObject, ok: Boolean, c: Ctx, steps: JSONArray, nxt: Int, who: String): Triple<Any?, Any?, Int> {
            val sp = st.optJSONObject(if (ok) "yes_set" else "no_set")
            if (sp != null && sp.optString("var").isNotEmpty()) {
                val nm = sp.optString("var")
                try {
                    val nv = K.setVarValue(sp.optString("op", "="), sp.optString("value", "1"), c.vars[nm] ?: 0.0, c.vars)
                    c.vars[nm] = nv; liveVars = HashMap(c.vars)
                    log("seq ${c.loop} 0 $who set $nm=${K.fmt(nv)}")
                } catch (_: Exception) {}
            }
            val s = if (ok) "yes" else "no"
            return when (st.optString("on_$s", if (ok) "Continue" else "Stop")) {
                "Stop" -> Triple(halt(c, "stopped by $who step"), null, nxt)
                "Next loop" -> Triple(null, "nextloop", nxt)
                "Go to step" -> Triple(null, null, (st.optInt("${s}_step", 1).coerceIn(1, steps.length())) - 1)
                "Next sequence" -> if (c.cur + 1 < c.seqs.length()) Triple(Pair("seq", c.cur + 1), null, nxt) else Triple(halt(c, "no next sequence"), null, nxt)
                "Go to sequence" -> seqIndex(c, st.optString("${s}_seq"))?.let { Triple(Pair("seq", it), null, nxt) }
                    ?: Triple(halt(c, "sequence not found"), null, nxt)
                "Run sequence & return" -> {
                    val j = seqIndex(c, st.optString("${s}_seq")) ?: return Triple(halt(c, "sequence not found"), null, nxt)
                    val r = callSeq(j, c)
                    Triple(r, null, nxt)
                }
                "Open project" -> {
                    if (!c.test) { openProject(c, st.optString("${s}_project")); c.stopReason = "opening project “${st.optString("${s}_project")}”"; stopFlag = true }
                    Triple("stop", null, nxt)
                }
                else -> Triple(null, null, nxt)
            }
        }

        // ---------------------------------------------- reading the screen
        fun area(st: JSONObject): Rect? {
            if (st.optBoolean("whole", false) || !st.has("aw")) return null
            val x = st.optInt("x"); val y = st.optInt("y")
            val w = st.optInt("aw", 300); val h = st.optInt("ah", 60)
            return Rect(x - w / 2, y - h / 2, x + w / 2, y + h / 2)
        }

        fun inArea(r: Rect, a: Rect?): Boolean = a == null || Rect.intersects(r, a)

        fun areaText(st: JSONObject): String {
            val s = svc() ?: return ""
            val a = area(st)
            return s.visibleTexts().filter { inArea(it.rect, a) }.joinToString("\n") { it.text }
        }

        fun takeBitmap(s: KPService?): Bitmap? {
            if (s == null || Build.VERSION.SDK_INT < 30) return null
            val l = CountDownLatch(1)
            var bm: Bitmap? = null
            s.shot { bm = it; l.countDown() }
            l.await(5, TimeUnit.SECONDS)
            return bm
        }

        fun hits(st: JSONObject, mode: String, kw: String): List<KPService.Hit> {
            val s = svc() ?: return emptyList()
            val a = area(st)
            val notKw = st.optString("not_kw")
            val found = s.visibleTexts().filter {
                inArea(it.rect, a) && K.kwMatch(mode, kw, it.text) && !K.isExcluded(it.text, notKw)
            }
            return tighten(s, found, mode, kw)
        }

        /** 'Contains' also matches big boxes (a whole mail) whose text has the
         *  phrase inside - tapping their middle misses. Keep the smallest, and
         *  in a long text tap the phrase's own spot. */
        fun tighten(s: KPService, found: List<KPService.Hit>, mode: String, kw: String): List<KPService.Hit> {
            if (mode == "equals" || found.size == 0) return found
            val small = found.filter { m -> found.none { o -> o !== m && m.rect.contains(o.rect) &&
                o.rect.width().toLong() * o.rect.height() < m.rect.width().toLong() * m.rect.height() } }
            val words = K.kwList(kw)
            val longest = words.maxOfOrNull { it.length } ?: 0
            val out = mutableListOf<KPService.Hit>()
            for (m in small) {
                if (m.text.length <= longest + 25 || m.node == null) { out += m; continue }
                var spot: Rect? = null
                for (w in words) {
                    val r = if (mode == "regex") (try { Regex(kw, RegexOption.IGNORE_CASE).find(m.text)?.range } catch (e: Exception) { null })
                        else m.text.indexOf(w, ignoreCase = true).let { i -> if (i >= 0) i until i + w.length else null }
                    if (r != null) { spot = s.spotOf(m.node, r.first, r.last + 1); if (spot != null) break }
                }
                // a long text with no exact spot is still tapped on its own box
                out += if (spot != null) KPService.Hit(m.text, spot, m.node) else m
            }
            return out
        }

        fun choose(ms0: List<KPService.Hit>, st: JSONObject, pid: String): KPService.Hit? {
            val ms = ms0.sortedWith(compareBy({ it.rect.top / 12 }, { it.rect.left }))
            if (ms.isEmpty()) return null
            return when (st.optString("which", "first")) {
                "last" -> ms.last()
                "number" -> ms.getOrNull(st.optInt("n", 1) - 1)
                "nearest" -> ms.minByOrNull { val dx = it.rect.centerX() - st.optInt("nx"); val dy = it.rect.centerY() - st.optInt("ny"); dx * dx + dy * dy }
                "next to word" -> {
                    val an = hits(st, "contains", st.optString("near"))
                    if (an.isEmpty()) null else ms.minByOrNull { m -> an.minOf { a -> Math.abs(m.rect.centerY() - a.rect.centerY()) * 3 + Math.abs(m.rect.centerX() - a.rect.centerX()) } }
                }
                "random" -> {
                    val done = picked.getOrPut(pid) { mutableListOf() }
                    var fresh = ms.filter { m -> done.all { (x, y) -> Math.abs(m.rect.centerX() - x) > 12 || Math.abs(m.rect.centerY() - y) > 12 } }
                    if (fresh.isEmpty()) { done.clear(); fresh = ms }
                    fresh.random()
                }
                else -> ms.first()
            }
        }

        // ---------------------------------------------- keys on a phone
        fun pressKey(k0: String): Boolean {
            val s = svc() ?: return false
            val k = k0.trim()
            val low = k.lowercase()
            K.NAV_KEYS.firstOrNull { it.lowercase() == low }?.let { return s.nav(it) }
            if (low == "back" || low == "esc" || low == "escape") return s.nav("Back")
            if (low.contains("enter")) return s.imeEnter()
            if (low == "space") return s.typeText(" ", true, false)
            if (low == "backspace") return s.backspace()
            if (!k.contains("+") && k.length <= 40 && !k.contains("(")) return s.typeText(k, true, false)
            return false
        }
    }
}
