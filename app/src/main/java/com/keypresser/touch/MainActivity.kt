package com.keypresser.touch

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * KeyPresser for Android: the same window as "New look" on the PC (the same
 * HTML page), talking to the engine inside the app instead of a PC server.
 */
class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    private var pendingEdit = -1

    private val camMicLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { res ->
        val camOk = res[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micOk = res[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val msg = when {
            camOk && micOk -> "✔ Camera + microphone allowed"
            camOk -> "✔ Camera allowed (mic off)"
            else -> "✖ Camera permission denied"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        Engine.status = msg
        Engine.rev++
    }

    inner class Bridge {
        @JavascriptInterface
        fun call(method: String, path: String, body: String): String = Api.call(method, path, body)
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        try { Store.init(this) } catch (_: Throwable) {}
        Api.ctx = applicationContext
        Api.activity = this
        Api.version = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "2.0" } catch (e: Exception) { "2.0" }
        Engine.onDone = { _ -> Remote.poke() }
        Engine.onStepPic = { lbl, ok, proj -> Remote.maybeSendStepPic(lbl, ok, proj) }
        Engine.onRunReport = { rep -> Remote.sendRunReport(rep) }
        try { Sched.init(applicationContext) } catch (_: Throwable) {}
        try { Remote.ensure(applicationContext) } catch (_: Throwable) {}

        try { WebView.setWebContentsDebuggingEnabled(true) } catch (_: Throwable) {}
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.textZoom = 100
        web.addJavascriptInterface(Bridge(), "KPB")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (pendingEdit >= 0) {
                    val i = pendingEdit; pendingEdit = -1
                    main.postDelayed({ web.evaluateJavascript("editStep($i)", null) }, 900)
                }
            }
        }

        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(if (isDark) Color.parseColor("#151B2E") else Color.WHITE)
        }
        val statusBarSpacer = View(this).apply {
            setBackgroundColor(Color.parseColor("#312E81"))
        }
        root.addView(statusBarSpacer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val lp = statusBarSpacer.layoutParams
            if (lp.height != bars.top) {
                lp.height = bars.top
                statusBarSpacer.layoutParams = lp
            }
            view.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(function(){const o=document.querySelector('.ovl');if(o){o.remove();return 1}return 0})()") { r ->
                    if (r != "1") moveTaskToBack(true)
                }
            }
        })

        setContentView(root)
        handle(intent)
        load()
    }

    private fun load() {
        val html = try {
            assets.open("main.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            WebUiAsset.html()
        }
        val shim = """<script>
window.KPAndroid=true;
(function(){const _f=window.fetch.bind(window);
window.fetch=function(u,o){u=String(u);if(u.startsWith('/api/')){const m=(o&&o.method)||'GET',b=(o&&typeof o.body=='string')?o.body:'';
 return new Promise(res=>setTimeout(()=>{let t;try{t=KPB.call(m,u,b)}catch(e){t=JSON.stringify({ok:false,msg:String(e)})}
 res(new Response(t,{status:200,headers:{'Content-Type':'application/json'}}))},0))}return _f(u,o)}})();
</script>"""
        val page = html.replaceFirst("<head>", "<head>$shim")
        web.loadDataWithBaseURL("https://keypresser.app/", page, "text/html", "utf-8", null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
        if (pendingEdit >= 0) {
            val i = pendingEdit; pendingEdit = -1
            main.postDelayed({ web.evaluateJavascript("editStep($i)", null) }, 600)
        }
    }

    override fun onResume() {
        super.onResume()
        Api.activity = this
        refreshKeepScreenOn()
    }

    fun refreshKeepScreenOn() {
        try {
            if (Engine.running || (Sched.active && Sched.awake)) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (_: Throwable) {}
    }

    // ---------------------------------------------------------------- run
    fun startRun(seq: JSONObject? = null, test: Boolean = false, delay: Int? = null, report: Engine.RunReportSpec? = null) {
        if (!test) Sched.cancel(applicationContext, quiet = true)
        if (KPService.inst == null) {
            Engine.status = "✖ Turn on Accessibility for KeyPresser (⋯ → Accessibility)"
            Engine.rev++
            openAccessibility()
            return
        }
        Overlay.hideSchedPanel()
        Overlay.showPanel(this)
        Engine.start(this, seq, test, delay ?: if (test) 1 else null, report)
        main.postDelayed({ moveTaskToBack(true) }, 250)       // show the app it works on
    }

    fun goBack() { moveTaskToBack(true) }

    fun comeBack() {
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    fun openAccessibility() {
        try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
    }

    fun requestCamMicPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            Toast.makeText(this, "✔ Camera + microphone already allowed", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            camMicLauncher.launch(missing.toTypedArray())
        } catch (_: Throwable) {}
    }

    // ---------------------------------------------------------------- tests / import
    private fun decode(b64: String): JSONObject? = try {
        JSONObject(String(Base64.decode(b64, Base64.DEFAULT)))
    } catch (e: Exception) { null }

    /** A project (PC format) or one sequence { loops, steps } -> project "Test". */
    private fun importTest(d: JSONObject) {
        val proj = if (d.has("seqs")) d else {
            var steps = d.optJSONArray("steps") ?: JSONArray()
            val old = setOf("tap", "nav", "text")
            if ((0 until steps.length()).any { steps.getJSONObject(it).optString("type") in old }) steps = Store.convertOld(steps)
            JSONObject().put("keypresser_project", 1).put("cur", 0).put("pvars", d.optJSONObject("vars") ?: JSONObject())
                .put("seqs", JSONArray().put(JSONObject().put("name", d.optString("name", "Test"))
                    .put("loops", d.opt("loops")?.toString() ?: "1").put("steps", steps)))
        }
        Store.write("Test", proj)
        Proj.open("Test")
        Engine.rev++
    }

    private fun handle(i: Intent?) {
        if (i == null) return
        if (i.getBooleanExtra("kp_log", false)) {
            val f = File(filesDir, "run_log.txt"); f.delete(); Engine.logFile = f
        }
        i.getStringExtra("kp_remote_b64")?.let { decode(it)?.let { d -> Remote.save(d) } }
        i.getStringExtra("kp_import_b64")?.let { decode(it)?.let { d -> importTest(d) } }
        i.getStringExtra("kp_run_b64")?.let { s ->
            decode(s)?.let { d ->
                importTest(d)
                val delay = i.getIntExtra("kp_delay", 2)
                main.postDelayed({ startRun(delay = delay) }, 800)
            }
        }
        if (i.getBooleanExtra("kp_open_editor", false)) pendingEdit = i.getIntExtra("kp_editor_index", 0)
        i.removeExtra("kp_run_b64"); i.removeExtra("kp_import_b64")
    }
}
