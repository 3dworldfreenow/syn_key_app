package com.keypresser.touch

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * Live-only WebRTC camera + audio foreground service.
 * NEVER records or writes video/audio to disk.
 * Communicates strictly with the signed KeyPresser server (/api/cam/<sid>/recv|send).
 */
class CamService : Service() {
    companion object {
        const val ACTION_START = "com.keypresser.touch.CAM_START"
        const val ACTION_STOP = "com.keypresser.touch.CAM_STOP"
        private const val CHANNEL_ID = "kp_live_cam"
        private const val NOTIF_ID = 4401
        private const val MAX_SESSION_MS = 6L * 3600L * 1000L
        private val SID_RE = Regex("^[A-Za-z0-9_-]{1,80}$")

        @Volatile var currentSid: String? = null
        @Volatile var running = false
        @Volatile private var inst: CamService? = null

        fun isValidSid(sid: String): Boolean = SID_RE.matches(sid)

        fun sendAsync(sid: String, msg: JSONObject) {
            if (!isValidSid(sid) || !Remote.on) return
            Thread({
                try {
                    Remote.http("POST", "/api/cam/$sid/send", msg.toString().toByteArray(), timeout = 15)
                } catch (_: Throwable) {}
            }, "kp cam send").apply { isDaemon = true; start() }
        }

        fun stopSession(ctx: Context, sid: String? = null, sendBye: Boolean = false) {
            val active = currentSid
            if (sid != null && sid != active) return
            val svc = inst
            if (svc != null) {
                if (sendBye && active != null) sendAsync(active, JSONObject().put("type", "bye"))
                svc.main.post { svc.shutdown() }
            } else {
                try { ctx.stopService(Intent(ctx, CamService::class.java)) } catch (_: Throwable) {}
            }
        }
    }

    private data class Quality(val w: Int, val h: Int, val fps: Int, val maxKbps: Int)

    private fun qualityFor(q: String): Quality = when (q.lowercase()) {
        "low" -> Quality(480, 360, 15, 300)
        "high" -> Quality(1280, 720, 30, 1800)
        else -> Quality(640, 480, 24, 800)
    }

    private val main = Handler(Looper.getMainLooper())
    private var stopTimer: Runnable? = null

    private var sid: String = ""
    @Volatile private var curCam: String = "back"
    @Volatile private var curQ: String = "mid"
    private var useMic: Boolean = true
    @Volatile private var stopping = false

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var capturer: CameraVideoCapturer? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var videoSender: RtpSender? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var remoteAudioTrack: AudioTrack? = null

    private var tracksAdded = false
    private var remoteDescSet = false
    private val pendingCands = mutableListOf<IceCandidate>()
    private val rtcLock = Any()

    private var audioMgr: AudioManager? = null
    private var prevAudioMode = AudioManager.MODE_NORMAL
    private var prevSpeaker = false
    private var audioSaved = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ""
        if (action == ACTION_STOP) {
            val active = currentSid
            if (active != null) sendAsync(active, JSONObject().put("type", "bye"))
            shutdown()
            return START_NOT_STICKY
        }

        val newSid = intent?.getStringExtra(CamActivity.EXTRA_SID) ?: ""
        if (!isValidSid(newSid)) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Only one live camera at a time
        if (running) cleanupResources()

        inst = this
        sid = newSid
        currentSid = newSid
        curCam = if (intent?.getStringExtra(CamActivity.EXTRA_CAM) == "front") "front" else "back"
        curQ = intent?.getStringExtra(CamActivity.EXTRA_Q)?.lowercase().let {
            if (it in setOf("low", "mid", "high")) it!! else "mid"
        }
        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        useMic = (intent?.getBooleanExtra(CamActivity.EXTRA_MIC, true) ?: true) && hasMicPerm
        val iceJson = intent?.getStringExtra(CamActivity.EXTRA_ICE) ?: "[]"

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            sendAsync(sid, JSONObject().put("type", "state").put("err", "no camera permission on this phone"))
            stopSelf()
            return START_NOT_STICKY
        }

        stopping = false
        running = true
        if (!startOngoingNotification(hasMicPerm)) {
            sendAsync(sid, JSONObject().put("type", "state").put("err", "could not start camera notification"))
            shutdown()
            return START_NOT_STICKY
        }

        // Auto-stop after 6 hours
        stopTimer?.let { main.removeCallbacks(it) }
        val timer = Runnable {
            if (running && currentSid == sid) {
                sendAsync(sid, JSONObject().put("type", "bye"))
                shutdown()
            }
        }
        stopTimer = timer
        main.postDelayed(timer, MAX_SESSION_MS)

        Thread({
            initAndRun(newSid, iceJson)
        }, "kp cam init").apply { isDaemon = true; start() }

        return START_NOT_STICKY
    }

    private fun startOngoingNotification(includeMic: Boolean): Boolean {
        return try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(CHANNEL_ID, "Live camera", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Ongoing notification while live camera is active"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
            val stopIntent = Intent(this, CamService::class.java).setAction(ACTION_STOP)
            val stopPi = PendingIntent.getService(
                this,
                1,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
            )
            val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("📷 Live camera on - KeyPresser")
                .setContentText("Live stream only — nothing is recorded")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
                .build()

            if (Build.VERSION.SDK_INT >= 29) {
                var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (Build.VERSION.SDK_INT >= 30 && includeMic && useMic) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID, notif, fgsType)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun initAndRun(mySid: String, iceJson: String) {
        try {
            setupAudioForCall()

            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                    .createInitializationOptions()
            )
            val egl = EglBase.create()
            eglBase = egl

            val encFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
            val decFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
            val pcf = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encFactory)
                .setVideoDecoderFactory(decFactory)
                .createPeerConnectionFactory()
            factory = pcf

            val iceServers = parseIce(iceJson)
            val rtcCfg = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }

            val peerConn = pcf.createPeerConnection(rtcCfg, object : PeerConnection.Observer {
                override fun onIceCandidate(cand: IceCandidate) {
                    sendAsync(
                        mySid,
                        JSONObject().put("type", "cand").put(
                            "c",
                            JSONObject()
                                .put("candidate", cand.sdp)
                                .put("sdpMid", cand.sdpMid ?: "")
                                .put("sdpMLineIndex", cand.sdpMLineIndex)
                        )
                    )
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val tr = transceiver?.receiver?.track()
                    if (tr is AudioTrack) {
                        remoteAudioTrack = tr
                        tr.setEnabled(true)
                        tr.setVolume(2.5)
                        enableSpeaker(true)
                    }
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    if (state == PeerConnection.IceConnectionState.CLOSED) {
                        if (!stopping && currentSid == mySid) main.post { shutdown() }
                    }
                }

                override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
                override fun onIceConnectionReceivingChange(p0: Boolean) {}
                override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
                override fun onAddStream(p0: MediaStream?) {}
                override fun onRemoveStream(p0: MediaStream?) {}
                override fun onDataChannel(p0: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
            }) ?: throw RuntimeException("could not create WebRTC connection")
            pc = peerConn

            // Video capture via Camera2Enumerator
            val enumerator = Camera2Enumerator(this)
            val names = enumerator.deviceNames
            if (names.isEmpty()) {
                throw RuntimeException("no camera found on this phone")
            }
            val wantFront = curCam == "front"
            val chosen = names.firstOrNull { if (wantFront) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it) }
                ?: names.first()
            curCam = if (enumerator.isFrontFacing(chosen)) "front" else "back"

            val cap = enumerator.createCapturer(chosen, object : CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(err: String?) {
                    sendAsync(mySid, JSONObject().put("type", "state").put("err", err ?: "camera error"))
                }
                override fun onCameraDisconnected() {
                    sendAsync(mySid, JSONObject().put("type", "state").put("err", "camera disconnected"))
                }
                override fun onCameraFreezed(err: String?) {}
                override fun onCameraOpening(name: String?) {}
                override fun onFirstFrameAvailable() {}
                override fun onCameraClosed() {}
            }) ?: throw RuntimeException("camera is busy or unavailable")
            capturer = cap

            val helper = SurfaceTextureHelper.create("kp-cam-tex", egl.eglBaseContext)
            surfaceHelper = helper
            val vSrc = pcf.createVideoSource(false)
            videoSource = vSrc
            cap.initialize(helper, applicationContext, vSrc.capturerObserver)
            val qSpec = qualityFor(curQ)
            cap.startCapture(qSpec.w, qSpec.h, qSpec.fps)
            videoTrack = pcf.createVideoTrack("kp_v", vSrc)

            // Audio capture (only when mic=true and permission granted)
            if (useMic) {
                val aConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                }
                val aSrc = pcf.createAudioSource(aConstraints)
                audioSource = aSrc
                audioTrack = pcf.createAudioTrack("kp_a", aSrc)
            }

            if (stopping || currentSid != mySid) return

            sendAsync(mySid, JSONObject().put("type", "state").put("msg", "camera on").put("cam", curCam))
            recvLoop(mySid)
        } catch (e: Throwable) {
            if (!stopping && currentSid == mySid) {
                sendAsync(mySid, JSONObject().put("type", "state").put("err", e.message ?: "camera failed"))
                main.post { shutdown() }
            }
        }
    }

    private fun recvLoop(mySid: String) {
        var after = 0L
        while (!stopping && currentSid == mySid) {
            try {
                val r = Remote.http("GET", "/api/cam/$mySid/recv?after=$after&wait=15", timeout = 25)
                if (r.optBoolean("ended")) {
                    main.post { if (currentSid == mySid) shutdown() }
                    return
                }
                if (r.has("n")) after = r.optLong("n", after)
                val msgs = r.optJSONArray("msgs")
                if (msgs != null) {
                    for (i in 0 until msgs.length()) {
                        val m = msgs.optJSONObject(i) ?: continue
                        handleMsg(mySid, m)
                    }
                }
            } catch (_: Throwable) {
                if (stopping || currentSid != mySid) return
                try { Thread.sleep(1500L) } catch (_: Throwable) {}
            }
        }
    }

    private fun handleMsg(mySid: String, m: JSONObject) {
        when (m.optString("type")) {
            "offer" -> handleOffer(mySid, m.optString("sdp"))
            "cand" -> {
                val c = m.optJSONObject("c") ?: return
                val candStr = c.optString("candidate")
                if (candStr.isEmpty()) return
                val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex", 0), candStr)
                synchronized(rtcLock) {
                    val peer = pc
                    if (peer != null && remoteDescSet) {
                        peer.addIceCandidate(cand)
                    } else {
                        pendingCands.add(cand)
                    }
                }
            }
            "ctl" -> {
                if (m.has("cam")) {
                    val want = if (m.optString("cam") == "front") "front" else "back"
                    if (want != curCam) {
                        val cap = capturer
                        if (cap != null) {
                            try {
                                cap.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                                    override fun onCameraSwitchDone(isFront: Boolean) {
                                        curCam = if (isFront) "front" else "back"
                                        sendAsync(mySid, JSONObject().put("type", "state").put("msg", "camera switched").put("cam", curCam))
                                    }
                                    override fun onCameraSwitchError(err: String?) {
                                        sendAsync(mySid, JSONObject().put("type", "state").put("err", err ?: "could not switch camera"))
                                    }
                                })
                            } catch (e: Throwable) {
                                sendAsync(mySid, JSONObject().put("type", "state").put("err", e.message ?: "could not switch camera"))
                            }
                        }
                    } else {
                        sendAsync(mySid, JSONObject().put("type", "state").put("msg", "camera on").put("cam", curCam))
                    }
                }
                if (m.has("q")) {
                    val qNew = m.optString("q").lowercase()
                    if (qNew in setOf("low", "mid", "high")) {
                        curQ = qNew
                        val spec = qualityFor(qNew)
                        try { capturer?.changeCaptureFormat(spec.w, spec.h, spec.fps) } catch (_: Throwable) {}
                        applyBitrate(videoSender, qNew)
                    }
                }
                if (m.has("talk")) {
                    val talking = m.optBoolean("talk")
                    enableSpeaker(true)
                    try { remoteAudioTrack?.setVolume(if (talking) 4.0 else 2.0) } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun handleOffer(mySid: String, sdpText: String) {
        val peer = pc ?: return
        if (sdpText.isEmpty()) return
        val offer = SessionDescription(SessionDescription.Type.OFFER, sdpText)
        peer.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                synchronized(rtcLock) {
                    remoteDescSet = true
                    if (!tracksAdded) {
                        tracksAdded = true
                        videoTrack?.let { vt ->
                            val sender = peer.addTrack(vt, listOf("kp"))
                            videoSender = sender
                            applyBitrate(sender, curQ)
                        }
                        audioTrack?.let { at -> peer.addTrack(at, listOf("kp")) }
                    }
                    for (c in pendingCands) {
                        try { peer.addIceCandidate(c) } catch (_: Throwable) {}
                    }
                    pendingCands.clear()
                }
                peer.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(ans: SessionDescription?) {
                        if (ans == null) return
                        peer.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                sendAsync(mySid, JSONObject().put("type", "answer").put("sdp", ans.description))
                            }
                            override fun onSetFailure(err: String?) {
                                sendAsync(mySid, JSONObject().put("type", "state").put("err", err ?: "failed to set answer"))
                            }
                        }, ans)
                    }
                    override fun onCreateFailure(err: String?) {
                        sendAsync(mySid, JSONObject().put("type", "state").put("err", err ?: "failed to create answer"))
                    }
                }, MediaConstraints())
            }
            override fun onSetFailure(err: String?) {
                sendAsync(mySid, JSONObject().put("type", "state").put("err", err ?: "failed to set offer"))
            }
        }, offer)
    }

    private fun applyBitrate(sender: RtpSender?, q: String) {
        val s = sender ?: return
        try {
            val spec = qualityFor(q)
            val params = s.parameters ?: return
            if (params.encodings.isNotEmpty()) {
                params.encodings[0].maxBitrateBps = spec.maxKbps * 1000
                s.parameters = params
            }
        } catch (_: Throwable) {}
    }

    private fun parseIce(iceJson: String): List<PeerConnection.IceServer> {
        val out = mutableListOf<PeerConnection.IceServer>()
        try {
            val arr = JSONArray(iceJson)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val urls = mutableListOf<String>()
                val ua = o.optJSONArray("urls")
                if (ua != null) {
                    for (j in 0 until ua.length()) ua.optString(j).takeIf { it.isNotBlank() }?.let { urls.add(it) }
                } else {
                    o.optString("urls").takeIf { it.isNotBlank() }?.let { urls.add(it) }
                    o.optString("url").takeIf { it.isNotBlank() }?.let { urls.add(it) }
                }
                if (urls.isEmpty()) continue
                val b = PeerConnection.IceServer.builder(urls)
                val user = o.optString("username")
                val cred = o.optString("credential")
                if (user.isNotEmpty()) b.setUsername(user)
                if (cred.isNotEmpty()) b.setPassword(cred)
                out.add(b.createIceServer())
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun setupAudioForCall() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioMgr = am
            if (!audioSaved) {
                prevAudioMode = am.mode
                @Suppress("DEPRECATION")
                prevSpeaker = am.isSpeakerphoneOn
                audioSaved = true
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            enableSpeaker(true)
        } catch (_: Throwable) {}
    }

    private fun enableSpeaker(on: Boolean) {
        val am = audioMgr ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31 && on) {
                val speaker = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) am.setCommunicationDevice(speaker)
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        } catch (_: Throwable) {}
    }

    private fun restoreAudio() {
        val am = audioMgr ?: return
        if (!audioSaved) return
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = prevSpeaker
            am.mode = prevAudioMode
        } catch (_: Throwable) {}
        audioSaved = false
    }

    private fun cleanupResources() {
        stopping = true
        stopTimer?.let { main.removeCallbacks(it) }
        stopTimer = null

        synchronized(rtcLock) {
            tracksAdded = false
            remoteDescSet = false
            pendingCands.clear()
        }

        try { capturer?.stopCapture() } catch (_: Throwable) {}
        try { capturer?.dispose() } catch (_: Throwable) {}
        capturer = null

        try { pc?.close() } catch (_: Throwable) {}
        try { pc?.dispose() } catch (_: Throwable) {}
        pc = null
        videoSender = null
        remoteAudioTrack = null

        try { videoTrack?.dispose() } catch (_: Throwable) {}
        videoTrack = null
        try { videoSource?.dispose() } catch (_: Throwable) {}
        videoSource = null
        try { audioTrack?.dispose() } catch (_: Throwable) {}
        audioTrack = null
        try { audioSource?.dispose() } catch (_: Throwable) {}
        audioSource = null
        try { surfaceHelper?.dispose() } catch (_: Throwable) {}
        surfaceHelper = null
        try { factory?.dispose() } catch (_: Throwable) {}
        factory = null
        try { eglBase?.release() } catch (_: Throwable) {}
        eglBase = null

        restoreAudio()
    }

    private fun shutdown() {
        cleanupResources()
        running = false
        currentSid = null
        if (inst === this) inst = null
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Throwable) {}
        stopSelf()
    }

    override fun onDestroy() {
        if (!stopping) cleanupResources()
        running = false
        currentSid = null
        if (inst === this) inst = null
        super.onDestroy()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(err: String?) {}
        override fun onSetFailure(err: String?) {}
    }
}
