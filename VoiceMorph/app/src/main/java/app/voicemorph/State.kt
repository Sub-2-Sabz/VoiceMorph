package app.voicemorph

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("vm", Context.MODE_PRIVATE)

    var voiceId: String
        get() = sp.getString("voice", "natural") ?: "natural"
        set(v) = sp.edit().putString("voice", v).apply()
    var route: Int
        get() = sp.getInt("route", 0)
        set(v) = sp.edit().putInt("route", v).apply()
    var group: Int
        get() = sp.getInt("group", 0)
        set(v) = sp.edit().putInt("group", v).apply()
    var aec: Boolean
        get() = sp.getBoolean("aec", false)
        set(v) = sp.edit().putBoolean("aec", v).apply()

    /** Fast mode uses a 1024 point FFT: about half the delay, weaker on deep voices. */
    var fast: Boolean
        get() = sp.getBoolean("fast", false)
        set(v) = sp.edit().putBoolean("fast", v).apply()
    var pitchOff: Float
        get() = sp.getFloat("pitchOff", 0f)
        set(v) = sp.edit().putFloat("pitchOff", v).apply()
    var formantOff: Float
        get() = sp.getFloat("formantOff", 0f)
        set(v) = sp.edit().putFloat("formantOff", v).apply()
    var gainDb: Float
        get() = sp.getFloat("gainDb", 0f)
        set(v) = sp.edit().putFloat("gainDb", v).apply()
    var gateDb: Float
        get() = sp.getFloat("gateDb", -90f)
        set(v) = sp.edit().putFloat("gateDb", v).apply()
}

/** What is currently selected, and the one place that turns it into engine parameters. */
object Live {
    @Volatile var voice: Voice = Voices.builtIn[0]
    @Volatile var pitchOff = 0f
    @Volatile var formantOff = 0f
    @Volatile var gainDb = 0f
    @Volatile var gateDb = -90f

    fun load(ctx: Context) {
        val s = Prefs(ctx)
        voice = Voices.byId(ctx, s.voiceId)
        pitchOff = s.pitchOff
        formantOff = s.formantOff
        gainDb = s.gainDb
        gateDb = s.gateDb
    }

    fun push() {
        val p = voice.p.copyOf()
        p[P.PITCH] += pitchOff
        p[P.FORMANT] += formantOff
        p[P.GAIN_DB] += gainDb
        // the slider wins when it is on; otherwise a pack may bring its own gate
        if (gateDb > -89f) p[P.GATE_DB] = gateDb
        Native.setParams(p)
    }
}

object Routes {
    val LABELS = arrayOf("Auto", "Speaker", "Wired", "Bluetooth")

    /** 0 = let Android decide, -1 = the chosen output is not connected. */
    fun deviceId(ctx: Context, route: Int): Int {
        if (route <= 0) return 0
        val wanted = when (route) {
            1 -> intArrayOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            2 -> intArrayOf(
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
            )
            else -> intArrayOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        }
        val am = ctx.getSystemService(AudioManager::class.java)
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) if (d.type in wanted) return d.id
        return -1
    }
}
