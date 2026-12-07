package app.voicemorph

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Keeps the engine alive while the screen is off or Discord is in front. */
class VoiceService : Service() {
    companion object {
        const val START = "app.voicemorph.START"
        const val STOP = "app.voicemorph.STOP"

        fun start(c: Context) {
            c.startForegroundService(Intent(c, VoiceService::class.java).setAction(START))
        }

        fun stop(c: Context) {
            c.startService(Intent(c, VoiceService::class.java).setAction(STOP))
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == STOP) {
            Session.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        if (!Session.start(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Session.stop()
        super.onDestroy()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("live", "Live voice", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, VoiceService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        val n = Notification.Builder(this, "live")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("VoiceMorph is live")
            .setContentText("Tap to open")
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }
    }
}

/** Process-wide engine session: start/stop, voice switching, neural model lifecycle. */
object Session {
    @Volatile var running = false
    @Volatile var error: String? = null
    @Volatile var note: String? = null

    private var neural: NeuralEngine? = null
    private var activeModel: String? = null
    private var gen = 0

    @Synchronized
    fun start(ctx: Context): Boolean {
        val prefs = Prefs(ctx)
        Live.load(ctx)
        error = null
        note = null
        stopNeural()
        var dev = Routes.deviceId(ctx, prefs.route)
        if (dev < 0) {
            note = "${Routes.LABELS[prefs.route]} is not connected, using Auto"
            dev = 0
        }
        Live.push()
        val rc = Native.start(if (prefs.fast) 1024 else 2048, dev, prefs.aec)
        if (rc != 0) {
            error = when (rc) {
                -1 -> "Couldn't open the audio output"
                -2 -> "Couldn't open the microphone"
                else -> "Audio failed to start"
            }
            running = false
            return false
        }
        running = true
        applyVoice(ctx)
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        gen++
        stopNeural()
        Native.stop()
    }

    /** Call after Live.voice or any tuning value changed. */
    @Synchronized
    fun applyVoice(ctx: Context) {
        Live.push()
        if (!running) return
        val v = Live.voice
        val m = v.model
        if (m == null) {
            gen++
            stopNeural()
            if (note?.startsWith("Neural") == true) note = null
            return
        }
        if (!NeuralFactory.available) {
            stopNeural()
            note = "Neural voices need the neural build, using effects only"
            return
        }
        if (m == activeModel) return
        stopNeural()
        val my = ++gen
        val eng = neural ?: NeuralFactory.create()?.also { neural = it } ?: return
        note = "Neural: loading ${v.name}…"
        Thread {
            val err = eng.load(m)
            synchronized(this) {
                if (my != gen || !running) return@Thread
                if (err != null) {
                    note = err
                    return@Thread
                }
                val f = FloatArray(4)
                Native.getStats(f)
                Native.setNeural(true)
                eng.startWorker(f[3].toInt(), v.modelRate, v.chunkMs, v.ctxMs)
                activeModel = m
                note = "Neural: ${v.name}"
            }
        }.start()
    }

    private fun stopNeural() {
        Native.setNeural(false)
        neural?.stop()
        activeModel = null
    }
}
