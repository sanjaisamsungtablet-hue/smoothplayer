package com.example.smoothplayer

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.DataSpace
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.jdtech.mpv.MPVLib

private const val ACCENT = 0xFFAFC6FF.toInt()
private const val PANEL = 0xF2202028.toInt()
private const val TILE = 0xFF2E2E3A.toInt()
private const val PICK = 1

class MainActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var mpv: MPVLib
    private lateinit var surface: SurfaceView
    private lateinit var panel: LinearLayout
    private lateinit var controls: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var time: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private var pending: String? = null
    private var ready = false
    private var dragging = false

    private val names = listOf("Brightness", "Saturation", "Contrast", "Gamma", "Hue", "Sharpness")
    private val values = IntArray(6)
    private var selected = 0
    private var frc = false
    private var deband = 0 // 0 none, 1 CPU, 2 GPU
    private var hdr = 0    // 0 off, 1 BT.2020, 2 PQ, 3 HLG

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        keepCrashReport()
        val crash = prefs.getString("crash", null)
        if (crash != null) {
            showCrash(crash)
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        for (i in names.indices) values[i] = prefs.getInt(names[i], 0)
        frc = prefs.getBoolean("frc", false)
        deband = prefs.getInt("deband", 0)
        hdr = prefs.getInt("hdr", 0)

        val lib = MPVLib.create(this)
        if (lib == null) {
            toast("Could not start the video engine")
            finish()
            return
        }
        mpv = lib
        mapOf(
            "profile" to "fast",
            "vo" to "gpu",
            "gpu-context" to "android",
            "opengl-es" to "yes",
            "hwdec" to "mediacodec,mediacodec-copy",
            "ao" to "audiotrack,opensles",
            "keep-open" to "yes",
            "framedrop" to "vo",
            // Tuned for Dimensity 7300 / Mali-G615 MC2
            "hwdec-codecs" to "h264,hevc,vp9",   // no AV1 hardware decoder
            "vd-lavc-threads" to "0",
            "vd-lavc-film-grain" to "cpu",
            "hdr-compute-peak" to "no",
            "deband-iterations" to "1",
            "deband-grain" to "16",
            "demuxer-max-bytes" to "64MiB",
            "demuxer-max-back-bytes" to "32MiB"
        ).forEach { (k, v) -> mpv.setOptionString(k, v) }
        mpv.init()
        ready = true

        buildUi()
        applyAll()
        openIntent(intent)
        tick()
    }

    // ---------- crash report ----------

    private fun keepCrashReport() {
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            prefs.edit().putString("crash", e.stackTraceToString().take(3000)).commit()
            next?.uncaughtException(t, e)
        }
    }

    private fun showCrash(text: String) {
        val box = column()
        box.addView(label("The app crashed last time. Send a screenshot of this.", 16f))
        box.addView(button("Clear and restart") {
            prefs.edit().remove("crash").commit()
            recreate()
        })
        box.addView(label(text, 11f))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(box)
        })
    }

    // ---------- layout ----------

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        surface.setOnClickListener {
            if (panel.visibility == View.VISIBLE) panel.visibility = View.GONE
            else controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        root.addView(surface, FrameLayout.LayoutParams(-1, -1))

        controls = column().apply { setBackgroundColor(0x99000000.toInt()) }
        seek = SeekBar(this)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {}
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                dragging = false
                mpv.command(arrayOf("seek", s.progress.toString(), "absolute"))
            }
        })
        time = label("0:00 / 0:00", 13f)
        controls.addView(seek)
        controls.addView(time)
        controls.addView(row(
            button("Open") { pick() },
            button("Play / Pause") { mpv.command(arrayOf("cycle", "pause")) },
            button("FRC") { showFrc() },
            button("Filters") { showFilters() },
            button("HDR") { showHdr() }
        ))
        root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        panel = column().apply {
            background = rounded(PANEL, false)
            visibility = View.GONE
            isClickable = true
        }
        val scroll = ScrollView(this).apply { addView(panel) }
        root.addView(scroll, FrameLayout.LayoutParams(dp(380).coerceAtMost(resources.displayMetrics.widthPixels), -2, Gravity.CENTER))
        setContentView(root)
    }

    private fun openPanel(title: String) {
        panel.removeAllViews()
        panel.visibility = View.VISIBLE
        panel.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(title, 18f), LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("✕") { panel.visibility = View.GONE })
        })
    }

    private fun showFrc() {
        openPanel("Frame Rate Conversion (FRC)")
        val s = Switch(this)
        s.text = "Enable frame interpolation (up to 60 fps)"
        s.setTextColor(Color.WHITE)
        s.isChecked = frc
        s.setOnCheckedChangeListener { _, on ->
            frc = on
            prefs.edit().putBoolean("frc", on).apply()
            applyFrc()
        }
        panel.addView(s)
    }

    private fun tabs(filters: Boolean) = row(
        button("✦ Filters", filters) { showFilters() },
        button("HDR Output", !filters) { showHdr() }
    )

    private fun showFilters() {
        openPanel("Video")
        panel.addView(tabs(true))
        panel.addView(row(
            label("Filters", 16f),
            button("Reset") { values.fill(0); applyFilters(); showFilters() },
            button("Save") {
                val e = prefs.edit()
                for (i in names.indices) e.putInt(names[i], values[i])
                e.apply()
                toast("Saved")
            }
        ))
        for (start in listOf(0, 3)) {
            panel.addView(row(*(start until start + 3).map { i ->
                button("${names[i]}\n${signed(values[i])}", i == selected) { selected = i; showFilters() }
            }.toTypedArray()))
        }

        val max = if (selected == 5) 5 else 100
        val name = label("${names[selected]}  ${signed(values[selected])}", 14f)
        val bar = SeekBar(this)
        bar.max = max * 2
        bar.progress = values[selected] + max
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                values[selected] = p - max
                name.text = "${names[selected]}  ${signed(values[selected])}"
                applyFilters()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) { showFilters() }
        })
        panel.addView(name)
        panel.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(button("−") { bar.progress -= 1; showFilters() })
            addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("+") { bar.progress += 1; showFilters() })
        })

        panel.addView(row(label("Deband", 16f), button("Reset") { setDeband(0) }))
        panel.addView(row(*listOf("None", "CPU", "GPU").mapIndexed { i, t ->
            button(t, i == deband) { setDeband(i) }
        }.toTypedArray()))
    }

    private fun showHdr() {
        openPanel("Video")
        panel.addView(tabs(false))
        listOf(
            "Off (SDR)\nStandard brightness and color",
            "BT.2020 · Wide color\nRicher colors",
            "BT.2100 PQ · Dynamic\nHigh contrast, bright highlights",
            "BT.2100 HLG · Soft\nLifts shadow detail"
        ).forEachIndexed { i, t ->
            panel.addView(button(t, i == hdr) {
                hdr = i
                prefs.edit().putInt("hdr", i).apply()
                applyHdr()
                showHdr()
            })
        }
        panel.addView(label("HDR output is experimental and needs Android 13+ and an HDR screen.", 12f))
    }

    // ---------- video settings ----------

    private fun applyAll() { applyFilters(); applyDeband(); applyFrc(); applyHdr() }

    private fun applyFilters() {
        listOf("brightness", "saturation", "contrast", "gamma", "hue").forEachIndexed { i, p ->
            mpv.setPropertyInt(p, values[i])
        }
        mpv.setPropertyDouble("sharpen", values[5] / 5.0)
    }

    private fun setDeband(mode: Int) {
        deband = mode
        prefs.edit().putInt("deband", mode).apply()
        applyDeband()
        showFilters()
    }

    private fun applyDeband() {
        // The CPU filter needs decoded frames in normal memory
        mpv.setPropertyString("hwdec", if (deband == 1) "mediacodec-copy" else "mediacodec,mediacodec-copy")
        mpv.setPropertyString("vf", if (deband == 1) "lavfi=[gradfun=radius=12]" else "")
        mpv.setPropertyString("deband", if (deband == 2) "yes" else "no")
    }

    // Blends neighbouring frames to match a 60 Hz screen
    private fun applyFrc() {
        val attrs = window.attributes
        attrs.preferredRefreshRate = if (frc) 60f else 0f
        window.attributes = attrs
        requestFrameRate()
        if (frc) {
            syncDisplayRate()
            mpv.setPropertyString("video-sync", "display-resample")
            mpv.setPropertyString("tscale", "oversample")
            mpv.setPropertyString("interpolation", "yes")
        } else {
            mpv.setPropertyString("interpolation", "no")
            mpv.setPropertyString("video-sync", "audio")
            mpv.setPropertyString("display-fps-override", "0")
        }
    }

    // Ask the 120 Hz panel to run at 60 Hz while interpolating
    private fun requestFrameRate() {
        val s = surface.holder.surface
        if (Build.VERSION.SDK_INT >= 30 && s.isValid) {
            s.setFrameRate(if (frc) 60f else 0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
    }

    // The phone may refuse 60 Hz, so give the engine the rate the screen really runs at
    private var rate = 0f
    private fun syncDisplayRate() {
        @Suppress("DEPRECATION")
        val now = windowManager.defaultDisplay.refreshRate
        rate = now
        mpv.setPropertyString("display-fps-override", now.toString())
    }

    private fun applyHdr() {
        mpv.setPropertyString("target-prim", if (hdr == 0) "auto" else "bt.2020")
        mpv.setPropertyString("target-trc", when (hdr) { 2 -> "pq"; 3 -> "hlg"; else -> "auto" })
        window.colorMode = when (hdr) {
            0 -> ActivityInfo.COLOR_MODE_DEFAULT
            1 -> ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
            else -> ActivityInfo.COLOR_MODE_HDR
        }
        applyDataSpace()
    }

    private fun applyDataSpace() {
        if (Build.VERSION.SDK_INT < 33) return
        // null until the view is on screen
        val control: SurfaceControl = surface.surfaceControl ?: return
        if (!control.isValid) return
        val space = when (hdr) {
            1 -> DataSpace.DATASPACE_BT2020
            2 -> DataSpace.DATASPACE_BT2020_PQ
            3 -> DataSpace.DATASPACE_BT2020_HLG
            else -> DataSpace.DATASPACE_SRGB
        }
        SurfaceControl.Transaction().setDataSpace(control, space).apply()
    }

    // ---------- playback ----------

    private fun pick() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(i, PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == PICK && result == RESULT_OK) data?.data?.let { play(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openIntent(intent)
    }

    private fun openIntent(i: Intent) {
        if (i.action == Intent.ACTION_VIEW) i.data?.let { play(it) }
    }

    private fun play(uri: Uri) {
        try {
            val fd = contentResolver.openFileDescriptor(uri, "r")?.detachFd() ?: return
            val path = "fdclose://$fd"
            if (surface.holder.surface.isValid) load(path) else pending = path
        } catch (e: Exception) {
            toast("Cannot open this file")
        }
    }

    private fun load(path: String) {
        mpv.command(arrayOf("loadfile", path))
        mpv.setPropertyBoolean("pause", false)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        mpv.attachSurface(holder.surface)
        mpv.setOptionString("force-window", "yes")
        mpv.setPropertyString("vo", "gpu")
        applyDataSpace()
        requestFrameRate()
        pending?.let { load(it) }
        pending = null
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        mpv.setPropertyString("android-surface-size", "${width}x$height")
        applyDataSpace()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        mpv.setPropertyString("vo", "null")
        mpv.setOptionString("force-window", "no")
        mpv.detachSurface()
    }

    private fun tick() {
        @Suppress("DEPRECATION")
        if (frc && windowManager.defaultDisplay.refreshRate != rate) syncDisplayRate()
        val pos = mpv.getPropertyInt("time-pos") ?: 0
        val length = mpv.getPropertyInt("duration") ?: 0
        seek.max = length
        if (!dragging) seek.progress = pos
        time.text = "${clock(pos)} / ${clock(length)}"
        handler.postDelayed({ tick() }, 500)
    }

    override fun onPause() {
        super.onPause()
        if (ready) mpv.setPropertyBoolean("pause", true)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (ready) {
            surface.holder.removeCallback(this)
            mpv.destroy()
            ready = false
        }
        super.onDestroy()
    }

    // ---------- small helpers ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun signed(v: Int) = if (v > 0) "+$v" else "$v"
    private fun clock(s: Int) = "%d:%02d".format(s / 60, s % 60)
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        for (v in views) addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
    }

    private fun label(t: String, size: Float) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(Color.WHITE)
        setPadding(dp(4), dp(8), dp(4), dp(4))
    }

    private fun rounded(color: Int, outlined: Boolean) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
        if (outlined) setStroke(dp(2), ACCENT)
    }

    private fun button(t: String, on: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        textSize = 12f
        setTextColor(if (on) ACCENT else Color.WHITE)
        background = rounded(TILE, on)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setOnClickListener { action() }
    }
}
