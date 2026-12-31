package com.keypresser.touch

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Tiny translucent activity launched on a signed `cam_start` command so Android
 * allows starting the camera|microphone foreground service (CamService).
 * Turns the screen on, asks for missing camera/mic permissions, starts CamService,
 * then finishes immediately.
 */
class CamActivity : Activity() {
    companion object {
        const val EXTRA_SID = "sid"
        const val EXTRA_CAM = "cam"
        const val EXTRA_Q = "q"
        const val EXTRA_MIC = "mic"
        const val EXTRA_ICE = "ice"
        private const val REQ_PERMS = 5102
    }

    private var sid = ""
    private var cam = "back"
    private var q = "mid"
    private var mic = true
    private var ice = "[]"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        turnScreenOn()

        sid = intent?.getStringExtra(EXTRA_SID) ?: ""
        cam = intent?.getStringExtra(EXTRA_CAM) ?: "back"
        q = intent?.getStringExtra(EXTRA_Q) ?: "mid"
        mic = intent?.getBooleanExtra(EXTRA_MIC, true) ?: true
        ice = intent?.getStringExtra(EXTRA_ICE) ?: "[]"

        if (sid.isEmpty()) {
            finish()
            return
        }

        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA)
        }
        if (mic && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (missing.isEmpty() || Build.VERSION.SDK_INT < 23) {
            launchCamService()
            finish()
        } else {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if (!hasCam) {
                CamService.sendAsync(sid, JSONObject().put("type", "state").put("err", "no camera permission on this phone"))
            } else {
                launchCamService()
            }
            finish()
        }
    }

    private fun launchCamService() {
        val hasMic = mic && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val svcIntent = Intent(this, CamService::class.java).apply {
            action = CamService.ACTION_START
            putExtra(EXTRA_SID, sid)
            putExtra(EXTRA_CAM, cam)
            putExtra(EXTRA_Q, q)
            putExtra(EXTRA_MIC, hasMic)
            putExtra(EXTRA_ICE, ice)
        }
        try {
            ContextCompat.startForegroundService(this, svcIntent)
        } catch (e: Throwable) {
            CamService.sendAsync(sid, JSONObject().put("type", "state").put("err", e.message ?: "could not start camera service"))
        }
    }

    private fun turnScreenOn() {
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
    }
}
