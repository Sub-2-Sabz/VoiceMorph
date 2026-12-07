package app.voicemorph

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Parameter slots. Keep in sync with enum Param in cpp/vm_dsp.h. */
object P {
    const val PITCH = 0
    const val FORMANT = 1
    const val MODE = 2 // 0 normal, 1 robot, 2 whisper
    const val RING_HZ = 3
    const val RING_MIX = 4
    const val DRIVE = 5
    const val CRUSH = 6
    const val TREM_DEPTH = 7
    const val TREM_HZ = 8
    const val VIB_DEPTH = 9
    const val VIB_HZ = 10
    const val LOW_DB = 11
    const val HIGH_DB = 12
    const val REVERB_MIX = 13
    const val REVERB_SIZE = 14
    const val GATE_DB = 15
    const val GAIN_DB = 16
    const val BYPASS = 17
    const val COUNT = 18

    /** JSON keys used by voice packs, same order as the slots above. */
    val KEYS = arrayOf(
        "pitch", "formant", "mode", "ring_hz", "ring_mix", "drive", "crush", "trem_depth", "trem_hz",
        "vib_depth", "vib_hz", "low_db", "high_db", "reverb_mix", "reverb_size", "gate_db", "gain_db", "bypass",
    )

    fun defaults() = FloatArray(COUNT).also {
        it[TREM_HZ] = 5f
        it[VIB_HZ] = 5f
        it[REVERB_SIZE] = 0.5f
        it[GATE_DB] = -90f
    }
}

enum class Group(val label: String) { CLASSIC("Classic"), ANIME("Anime"), MINE("My packs") }

class Voice(
    val id: String,
    val name: String,
    val emoji: String,
    val tag: String,
    val group: Group,
    val p: FloatArray,
    /** Absolute path of an ONNX model, or null for a pure DSP voice. */
    val model: String? = null,
    val modelRate: Int = 16000,
    val chunkMs: Int = 40,
    val ctxMs: Int = 200,
)

object Voices {
    private fun mk(id: String, name: String, emoji: String, tag: String, g: Group, vararg kv: Pair<Int, Float>): Voice {
        val p = P.defaults()
        for ((k, v) in kv) p[k] = v
        return Voice(id, name, emoji, tag, g, p)
    }

    val builtIn: List<Voice> = listOf(
        // ---- Classic archetypes ----
        mk("natural", "Natural", "🎤", "Your own voice, no delay", Group.CLASSIC, P.BYPASS to 1f),
        mk("deep", "Deep Man", "🧔", "Low and warm", Group.CLASSIC,
            P.PITCH to -4f, P.FORMANT to -2.5f, P.LOW_DB to 3f),
        mk("woman", "Smooth Woman", "👩", "Bright and clear", Group.CLASSIC,
            P.PITCH to 4.5f, P.FORMANT to 2.5f, P.HIGH_DB to 1.5f),
        mk("giant", "Giant", "🗿", "Slow and huge", Group.CLASSIC,
            P.PITCH to -9f, P.FORMANT to -6f, P.LOW_DB to 4f, P.REVERB_MIX to 0.15f, P.REVERB_SIZE to 0.3f),
        mk("chipmunk", "Chipmunk", "🐿️", "Tiny and quick", Group.CLASSIC,
            P.PITCH to 11f, P.FORMANT to 5f),
        mk("robot", "Robot", "🤖", "Classic android", Group.CLASSIC,
            P.MODE to 1f, P.FORMANT to -1f, P.DRIVE to 0.2f, P.HIGH_DB to 3f),
        mk("alien", "Alien", "👽", "Not from here", Group.CLASSIC,
            P.PITCH to 3f, P.FORMANT to 6f, P.VIB_DEPTH to 1.2f, P.VIB_HZ to 6f,
            P.RING_HZ to 120f, P.RING_MIX to 0.25f, P.REVERB_MIX to 0.15f),
        mk("demon", "Demon", "👹", "Hellish growl", Group.CLASSIC,
            P.PITCH to -7f, P.FORMANT to -4f, P.DRIVE to 0.5f, P.LOW_DB to 4f,
            P.REVERB_MIX to 0.25f, P.REVERB_SIZE to 0.6f),
        mk("ghost", "Ghost", "👻", "Cold whisper in the room", Group.CLASSIC,
            P.MODE to 2f, P.REVERB_MIX to 0.5f, P.REVERB_SIZE to 0.9f, P.TREM_DEPTH to 0.35f, P.TREM_HZ to 4f),
        mk("whisper", "Whisper", "🤫", "Quiet and breathy", Group.CLASSIC, P.MODE to 2f, P.GAIN_DB to 3f),
        mk("phone", "Old Telephone", "☎️", "Thin and crackly", Group.CLASSIC,
            P.LOW_DB to -18f, P.HIGH_DB to -14f, P.CRUSH to 0.25f, P.DRIVE to 0.3f, P.GAIN_DB to 3f),
        mk("monster", "Monster", "🦖", "Pure rumble", Group.CLASSIC,
            P.PITCH to -12f, P.FORMANT to -8f, P.DRIVE to 0.7f, P.CRUSH to 0.2f, P.REVERB_MIX to 0.2f),
        // ---- Anime-style archetypes ----
        mk("idol", "Kawaii Idol", "🎀", "Sweet and sparkly", Group.ANIME,
            P.PITCH to 6f, P.FORMANT to 3.5f, P.HIGH_DB to 3f, P.VIB_DEPTH to 0.2f, P.VIB_HZ to 5.5f, P.REVERB_MIX to 0.1f),
        mk("genki", "Genki Girl", "⭐", "Loud and cheerful", Group.ANIME,
            P.PITCH to 8f, P.FORMANT to 4f, P.HIGH_DB to 2f),
        mk("senpai", "Cool Senpai", "😎", "Calm and smooth", Group.ANIME,
            P.PITCH to -2f, P.FORMANT to -1f, P.LOW_DB to 2f),
        mk("hero", "Shounen Hero", "🔥", "Fired up", Group.ANIME,
            P.PITCH to 1f, P.FORMANT to 1f, P.DRIVE to 0.15f, P.HIGH_DB to 2f),
        mk("ojou", "Ojou-sama", "👑", "Elegant and proud", Group.ANIME,
            P.PITCH to 3.5f, P.FORMANT to 2.5f, P.HIGH_DB to 1f, P.REVERB_MIX to 0.12f, P.REVERB_SIZE to 0.4f),
        mk("master", "Wise Master", "🧙", "Old and calm", Group.ANIME,
            P.PITCH to -3f, P.FORMANT to -2f, P.VIB_DEPTH to 0.25f, P.VIB_HZ to 4f, P.REVERB_MIX to 0.15f),
        mk("fox", "Fox Spirit", "🦊", "Playful and mystic", Group.ANIME,
            P.PITCH to 9f, P.FORMANT to 4.5f, P.VIB_DEPTH to 0.4f, P.VIB_HZ to 6f,
            P.REVERB_MIX to 0.2f, P.REVERB_SIZE to 0.6f),
        mk("darklord", "Dark Lord", "😈", "Cold and commanding", Group.ANIME,
            P.PITCH to -6f, P.FORMANT to -3f, P.DRIVE to 0.3f, P.LOW_DB to 3f,
            P.REVERB_MIX to 0.3f, P.REVERB_SIZE to 0.7f),
    )

    fun packsDir(ctx: Context): File = File(ctx.filesDir, "packs").apply { mkdirs() }

    /** Custom voices: every *.json in the packs folder. See README for the format. */
    fun loadPacks(ctx: Context): List<Voice> {
        val dir = packsDir(ctx)
        val out = ArrayList<Voice>()
        for (f in dir.listFiles { x -> x.extension.equals("json", true) }.orEmpty().sortedBy { it.name }) {
            try {
                val j = JSONObject(f.readText())
                val p = P.defaults()
                for (i in P.KEYS.indices) if (j.has(P.KEYS[i])) p[i] = j.getDouble(P.KEYS[i]).toFloat()
                val wanted = j.optString("model", "")
                val modelFile = if (wanted.isNotEmpty()) File(dir, File(wanted).name) else null
                val model = modelFile?.takeIf { it.exists() }?.absolutePath
                val fallbackTag = when {
                    wanted.isEmpty() -> "Custom pack"
                    model == null -> "Model file missing"
                    else -> "Neural voice"
                }
                out += Voice(
                    id = "pack:" + f.nameWithoutExtension,
                    name = j.optString("name", f.nameWithoutExtension),
                    emoji = j.optString("emoji", "🎭"),
                    tag = j.optString("tagline", fallbackTag),
                    group = Group.MINE,
                    p = p,
                    model = model,
                    modelRate = j.optInt("model_rate", 16000),
                    chunkMs = j.optInt("chunk_ms", 40),
                    ctxMs = j.optInt("context_ms", 200),
                )
            } catch (e: Exception) {
                // a broken pack file is skipped, never fatal
            }
        }
        return out
    }

    fun all(ctx: Context): List<Voice> = builtIn + loadPacks(ctx)
    fun byId(ctx: Context, id: String): Voice = all(ctx).firstOrNull { it.id == id } ?: builtIn[0]
}
