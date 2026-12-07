package app.voicemorph

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.math.log10
import kotlin.math.max

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var power: PowerView
    private lateinit var status: TextView
    private lateinit var note: TextView
    private lateinit var grid: LinearLayout
    private var group = Group.CLASSIC
    private var voices: List<Voice> = emptyList()

    private val ui = Handler(Looper.getMainLooper())
    private val stats = FloatArray(4)
    private var shown = 0f
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 50)
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = Prefs(this)
        Live.load(this)
        voices = Voices.all(this)
        group = Group.values()[prefs.group.coerceIn(0, Group.values().size - 1)]
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Theme.BG)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(root)
            setOnApplyWindowInsetsListener { v, ins ->
                val top: Int
                val bottom: Int
                if (Build.VERSION.SDK_INT >= 30) {
                    val i = ins.getInsets(WindowInsets.Type.systemBars())
                    top = i.top
                    bottom = i.bottom
                } else {
                    top = ins.systemWindowInsetTop
                    bottom = ins.systemWindowInsetBottom
                }
                v.setPadding(0, top, 0, bottom)
                ins
            }
        }
        setContentView(scroll)

        // header + power
        root.addView(label("VoiceMorph", 26f, bold = true), lp(top = 8))
        root.addView(label("Live voice changer", 13f, Theme.MUTED))
        power = PowerView(this).apply { setOnClickListener { togglePower() } }
        root.addView(power, LinearLayout.LayoutParams(dp(200), dp(200)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(18)
        })
        status = label("", 16f, bold = true).apply { gravity = Gravity.CENTER }
        note = label("", 12.5f, Theme.MUTED).apply { gravity = Gravity.CENTER }
        root.addView(status, lp(top = 12))
        root.addView(note, lp(top = 2))

        // output
        root.addView(section("Output"), lp(top = 24))
        root.addView(chips(Routes.LABELS.toList(), prefs.route) {
            prefs.route = it
            restartIfRunning()
        }, lp(top = 8))

        // voices
        root.addView(section("Voices"), lp(top = 24))
        root.addView(chips(Group.values().map { it.label }, group.ordinal) {
            group = Group.values()[it]
            prefs.group = it
            buildGrid()
        }, lp(top = 8))
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(grid, lp(top = 8))
        buildGrid()

        // fine tune
        root.addView(section("Fine tune"), lp(top = 24))
        val sliders = listOf(
            SliderRow(this, "Pitch", -12f, 12f, 0.5f, Live.pitchOff, { "%+.1f st".format(it) }) {
                Live.pitchOff = it; prefs.pitchOff = it; Live.push()
            },
            SliderRow(this, "Voice size (formant)", -6f, 6f, 0.5f, Live.formantOff, { "%+.1f st".format(it) }) {
                Live.formantOff = it; prefs.formantOff = it; Live.push()
            },
            SliderRow(this, "Output volume", -12f, 18f, 1f, Live.gainDb, { "%+.0f dB".format(it) }) {
                Live.gainDb = it; prefs.gainDb = it; Live.push()
            },
            SliderRow(this, "Noise gate", -70f, -20f, 1f, if (Live.gateDb <= -89f) -70f else Live.gateDb,
                { if (it <= -70f) "Off" else "%.0f dB".format(it) }) {
                val g = if (it <= -70f) -90f else it
                Live.gateDb = g; prefs.gateDb = g; Live.push()
            },
        )
        sliders.forEach { root.addView(it, lp(top = 8)) }
        val reset = label("Reset fine tune", 13f, Theme.ACCENT, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(4))
            setOnClickListener {
                Live.pitchOff = 0f; Live.formantOff = 0f; Live.gainDb = 0f; Live.gateDb = -90f
                prefs.pitchOff = 0f; prefs.formantOff = 0f; prefs.gainDb = 0f; prefs.gateDb = -90f
                sliders[0].set(0f); sliders[1].set(0f); sliders[2].set(0f); sliders[3].set(-70f)
                Live.push()
            }
        }
        root.addView(reset, lp())

        // settings
        root.addView(section("Settings"), lp(top = 16))
        root.addView(switchRow("Fast mode", "About half the delay, but weaker on deep voices", prefs.fast) {
            prefs.fast = it; restartIfRunning()
        }, lp(top = 8))
        root.addView(switchRow("Echo guard", "Helps when the speaker is near the mic, slightly lowers quality", prefs.aec) {
            prefs.aec = it; restartIfRunning()
        }, lp(top = 8))

        // packs
        val add = label("＋  Add voice pack", 14f, Theme.ACCENT, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(14))
            background = rounded(Theme.SURFACE, 16)
            setOnClickListener {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
                    REQ_IMPORT,
                )
            }
        }
        root.addView(add, lp(top = 16))
        root.addView(
            label("Pick .json voice packs, plus any .onnx model files they use.", 11.5f, Theme.MUTED)
                .apply { gravity = Gravity.CENTER }, lp(top = 6),
        )

        root.addView(section("How to use with Discord"), lp(top = 24))
        root.addView(
            label(
                "Android lets only one app use the microphone at a time, so Discord on this same phone " +
                    "can't hear VoiceMorph. Run VoiceMorph here and send its sound into the device that runs " +
                    "Discord (your PC or a second phone): a cable or USB audio into its mic or line-in, " +
                    "Bluetooth, or the speaker held close to its mic.",
                12.5f, Theme.MUTED,
            ).apply { setLineSpacing(0f, 1.15f) }, lp(top = 6),
        )
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private fun buildGrid() {
        grid.removeAllViews()
        val list = voices.filter { it.group == group }
        if (list.isEmpty()) {
            grid.addView(label("No packs yet. Tap “Add voice pack” below.", 13f, Theme.MUTED).apply {
                setPadding(0, dp(12), 0, dp(4))
            })
            return
        }
        for (pair in list.chunked(2)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, v ->
                val card = voiceCard(v, v.id == Live.voice.id) { select(v) }
                row.addView(card, LinearLayout.LayoutParams(0, MATCH, 1f).apply {
                    topMargin = dp(8)
                    if (i == 0) marginEnd = dp(4) else marginStart = dp(4)
                })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            grid.addView(row, lp())
        }
    }

    private fun select(v: Voice) {
        Live.voice = v
        prefs.voiceId = v.id
        Session.applyVoice(this)
        buildGrid()
    }

    private fun togglePower() {
        if (Session.running) {
            VoiceService.stop(this)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val perms = if (Build.VERSION.SDK_INT >= 33) {
                arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS")
            } else {
                arrayOf(Manifest.permission.RECORD_AUDIO)
            }
            requestPermissions(perms, REQ_PERM)
            return
        }
        Session.error = null
        VoiceService.start(this)
    }

    private fun restartIfRunning() {
        if (Session.running) VoiceService.start(this)
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (req != REQ_PERM) return
        val i = perms.indexOf(Manifest.permission.RECORD_AUDIO)
        if (i >= 0 && res.getOrNull(i) == PackageManager.PERMISSION_GRANTED) {
            Session.error = null
            VoiceService.start(this)
        } else {
            Session.error = "Microphone permission is needed"
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_IMPORT || res != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.data?.let { uris += it }
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris += cd.getItemAt(i).uri }
        val n = uris.count { importFile(it) }
        Toast.makeText(this, if (n > 0) "Added $n file(s)" else "Only .json and .onnx files are accepted", Toast.LENGTH_SHORT).show()
        prefs.group = Group.MINE.ordinal
        recreate()
    }

    private fun importFile(u: Uri): Boolean {
        val name = contentResolver.query(u, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        } ?: return false
        val safe = File(name).name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
        if (!(safe.endsWith(".json", true) || safe.endsWith(".onnx", true))) return false
        return try {
            contentResolver.openInputStream(u)?.use { i ->
                File(Voices.packsDir(this), safe).outputStream().use { o -> i.copyTo(o) }
            } != null
        } catch (e: Exception) {
            false
        }
    }

    private fun refresh() {
        Native.getStats(stats)
        val on = Session.running
        power.on = on
        val db = 20f * log10(max(stats[0], 1e-5f))
        val target = ((db + 60f) / 60f).coerceIn(0f, 1f)
        shown = if (target > shown) target else shown * 0.85f + target * 0.15f
        power.level = if (on) shown else 0f

        val err = Session.error
        when {
            err != null -> {
                status.setIfChanged(err)
                status.setTextColor(Theme.ERROR)
            }
            on -> {
                status.setIfChanged("Live · ${Live.voice.name}")
                status.setTextColor(Theme.TEXT)
            }
            else -> {
                status.setIfChanged("Tap to go live")
                status.setTextColor(Theme.MUTED)
            }
        }
        val extra = Session.note
        val line = if (on) {
            "~%d ms delay · %.1f kHz".format(stats[2].toInt(), stats[3] / 1000f) + (if (extra != null) "\n$extra" else "")
        } else {
            extra ?: ""
        }
        note.setIfChanged(line)
    }

    private companion object {
        const val REQ_PERM = 7
        const val REQ_IMPORT = 11
    }
}
