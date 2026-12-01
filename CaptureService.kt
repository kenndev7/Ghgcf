package com.fisch.macro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CaptureService : Service() {

    // ---- Parámetros del detector (independiente del color de la barra) ----
    private val SCALE = 2                 // captura a media resolución
    private val SIDE = 7                  // px a cada lado para medir contraste del indicador
    private val INDICATOR_MIN_CONTRAST = 90
    private val UNIFORM_TOL = 50          // tolerancia de color a lo largo de la línea
    private val UNIFORM_MIN = 0.5f        // % de filas que deben ser del mismo color
    private val BLOCK_DIFF = 36           // diferencia mínima bloque vs pista
    private val ALPHA = 0xFF000000.toInt()

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capW = 0
    private var capH = 0
    @Volatile private var scrW = 0
    @Volatile private var scrH = 0
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private val thread = HandlerThread("fisch-detect").also { it.start() }
    private lateinit var bg: Handler
    private val ui = Handler(Looper.getMainLooper())
    private var bubble: View? = null
    private var toggleBtn: TextView? = null
    @Volatile private var running = false
    @Volatile private var holding = false
    @Volatile private var dumpNext = false
    private var lost = 0
    private var lastCenter = -1f
    private var lastSizeCheck = 0L

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun readData(i: Intent?): Intent? =
        if (Build.VERSION.SDK_INT >= 33) i?.getParcelableExtra("data", Intent::class.java)
        else i?.getParcelableExtra<Intent>("data")

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null) return START_NOT_STICKY
        startForegroundNotif()
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = readData(intent)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        bg = Handler(thread.looper)

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, bg)

        val (w, h) = screenSize()
        scrW = w; scrH = h
        capW = max(2, w / SCALE); capH = max(2, h / SCALE)
        val r = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = r
        vd = mp.createVirtualDisplay(
            "fisch", capW, capH, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, bg
        )
        r.setOnImageAvailableListener({ onFrame(it) }, bg)
        showBubble()
        return START_NOT_STICKY
    }

    private fun startForegroundNotif() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("fisch", "Fisch Macro", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "fisch")
            .setContentTitle("Fisch Macro activo")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        val m = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(m)
        return m.widthPixels to m.heightPixels
    }

    // ---------------- Captura ----------------

    private fun onFrame(r: ImageReader) {
        val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastSizeCheck > 1000) { lastSizeCheck = now; bg.post { ensureSize() } }
            if (running || dumpNext) analyze(img)
        } finally {
            img.close()
        }
    }

    private fun ensureSize() {
        val (w, h) = screenSize()
        val nw = max(2, w / SCALE); val nh = max(2, h / SCALE)
        if (nw == capW && nh == capH) return
        capW = nw; capH = nh; scrW = w; scrH = h
        val old = reader
        val nr = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 2)
        nr.setOnImageAvailableListener({ onFrame(it) }, bg)
        vd?.resize(nw, nh, resources.displayMetrics.densityDpi)
        vd?.surface = nr.surface
        reader = nr
        runCatching { old?.close() }
    }

    // ---------------- Detección genérica ----------------
    // Idea: no depende de colores fijos.
    //  * Indicador = línea vertical fina, de color uniforme, que contrasta con AMBOS lados.
    //  * Pista     = color dominante (mediana) de la banda central.
    //  * Bloque    = tramo continuo que difiere del color de la pista.

    private fun dist(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int) =
        abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2)

    private fun median(a: IntArray): Int { val s = a.copyOf(); s.sort(); return s[s.size / 2] }

    private fun analyze(img: Image) {
        val w = img.width; val h = img.height
        val x0 = (prefs.getFloat("rx0", 0.30f) * w).toInt().coerceIn(0, w - 2)
        val x1 = (prefs.getFloat("rx1", 0.70f) * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (prefs.getFloat("ry0", 0.74f) * h).toInt().coerceIn(0, h - 2)
        val y1 = (prefs.getFloat("ry1", 0.86f) * h).toInt().coerceIn(y0 + 1, h)
        val rw = x1 - x0; val rh = y1 - y0
        if (rw < 60 || rh < 8) return

        val plane = img.planes[0]
        val buf = plane.buffer
        val rs = plane.rowStride; val ps = plane.pixelStride
        val px = IntArray(rw * rh)
        for (y in 0 until rh) {
            val base = (y0 + y) * rs
            for (i in 0 until rw) {
                val idx = base + (x0 + i) * ps
                px[y * rw + i] = ALPHA or
                    ((buf.get(idx).toInt() and 0xFF) shl 16) or
                    ((buf.get(idx + 1).toInt() and 0xFF) shl 8) or
                    (buf.get(idx + 2).toInt() and 0xFF)
            }
        }

        // Color medio por columna en la banda central
        val bs = (rh * 0.35f).toInt()
        val be = max(bs + 1, (rh * 0.65f).toInt())
        val n = be - bs
        val cr = IntArray(rw); val cg = IntArray(rw); val cb = IntArray(rw)
        for (i in 0 until rw) {
            var sr = 0; var sg = 0; var sb = 0
            for (y in bs until be) {
                val p = px[y * rw + i]
                sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255
            }
            cr[i] = sr / n; cg[i] = sg / n; cb[i] = sb / n
        }

        // --- Indicador: línea vertical fina, uniforme, que contrasta con ambos lados ---
        val ys = (rh * 0.2f).toInt()
        val ye = max(ys + 1, (rh * 0.8f).toInt())
        val sc = FloatArray(rw)
        var bestS = 0f; var bestX = -1
        for (i in SIDE until rw - SIDE) {
            val dl = dist(cr[i], cg[i], cb[i], cr[i - SIDE], cg[i - SIDE], cb[i - SIDE])
            val dr = dist(cr[i], cg[i], cb[i], cr[i + SIDE], cg[i + SIDE], cb[i + SIDE])
            val c = min(dl, dr)
            if (c < INDICATOR_MIN_CONTRAST) continue
            var ok = 0
            for (y in ys until ye) {
                val p = px[y * rw + i]
                if (dist((p shr 16) and 255, (p shr 8) and 255, p and 255, cr[i], cg[i], cb[i]) < UNIFORM_TOL) ok++
            }
            val u = ok.toFloat() / (ye - ys)
            if (u < UNIFORM_MIN) continue
            sc[i] = c * u
            if (sc[i] > bestS) { bestS = sc[i]; bestX = i }
        }
        var indX = -1f; var indL = -1; var indR = -1
        if (bestX >= 0) {
            var l = bestX; var r = bestX
            while (l > 0 && sc[l - 1] >= bestS * 0.6f) l--
            while (r < rw - 1 && sc[r + 1] >= bestS * 0.6f) r++
            indL = l; indR = r; indX = (l + r) / 2f
        }

        // --- Bloque: tramo que difiere del color de la pista ---
        val tr = median(cr); val tg = median(cg); val tb = median(cb)
        val diff = BooleanArray(rw) { dist(cr[it], cg[it], cb[it], tr, tg, tb) > BLOCK_DIFF }
        val ind = BooleanArray(rw) { indL >= 0 && it >= indL - 3 && it <= indR + 3 }

        var bestA = -1; var bestB = -1; var bestScore = -1
        fun consider(a: Int, b: Int) {
            val width = b - a + 1
            if (width < rw * 0.04f || width > rw * 0.5f) return
            var lt = 0; var rt = 0
            for (k in max(0, a - 8) until a) if (!diff[k] && !ind[k]) lt++
            for (k in (b + 1)..min(rw - 1, b + 8)) if (!diff[k] && !ind[k]) rt++
            val score = width + (if (lt >= 3 && rt >= 3) 1000 else 0)
            if (score > bestScore) { bestScore = score; bestA = a; bestB = b }
        }
        var a = -1; var last = -1
        for (i in 0 until rw) {
            if (ind[i]) { if (a >= 0) last = i; continue }
            if (diff[i]) { if (a < 0) a = i; last = i }
            else if (a >= 0 && i - last > 3) { consider(a, last); a = -1 }
        }
        if (a >= 0) consider(a, last)

        if (dumpNext) { dumpNext = false; saveDebug(px, rw, rh, indX, bestA, bestB, tr, tg, tb) }
        if (!running) return

        // --- Decisión ---
        val center: Float = when {
            bestA >= 0 -> { val c = (bestA + bestB) / 2f; lastCenter = c; c }
            indX >= 0 && lastCenter >= 0 && lost < 10 -> lastCenter
            else -> -1f
        }
        if (indX < 0 || center < 0) {
            lost++
            if (lost >= 8) setHold(false)
            if (lost > 40) lastCenter = -1f
            return
        }
        lost = 0
        val want = if (abs(indX - center) < 1.5f) holding else indX > center
        setHold(want)
    }

    private fun setHold(h: Boolean) {
        if (h == holding) return
        holding = h
        TapService.instance?.setHold(h, scrW * 0.5f, scrH * 0.3f)
    }

    // ---------------- Depuración: guarda lo que "ve" el detector ----------------

    private fun saveDebug(px: IntArray, rw: Int, rh: Int, indX: Float, a: Int, b: Int, tr: Int, tg: Int, tb: Int) {
        val k = 3
        val small = Bitmap.createBitmap(px, rw, rh, Bitmap.Config.ARGB_8888)
        val bmp = Bitmap.createScaledBitmap(small, rw * k, rh * k, false).copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(bmp)
        val red = Paint().apply { color = Color.RED; strokeWidth = 3f }
        val grn = Paint().apply { color = Color.GREEN; strokeWidth = 3f }
        val txt = Paint().apply { color = Color.YELLOW; textSize = 22f }
        if (indX >= 0) c.drawLine(indX * k, 0f, indX * k, bmp.height.toFloat(), red)
        if (a >= 0) {
            c.drawLine(a * k.toFloat(), 0f, a * k.toFloat(), bmp.height.toFloat(), grn)
            c.drawLine((b + 1) * k.toFloat(), 0f, (b + 1) * k.toFloat(), bmp.height.toFloat(), grn)
        }
        c.drawText("ind=${indX} bloque=$a..$b pista=($tr,$tg,$tb)", 6f, 24f, txt)
        if (Build.VERSION.SDK_INT < 29) {
            ui.post { Toast.makeText(this, "Guardar capturas requiere Android 10+", Toast.LENGTH_SHORT).show() }
            return
        }
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "fisch_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FischMacro")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return
        contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        ui.post { Toast.makeText(this, "Guardado en Pictures/FischMacro", Toast.LENGTH_SHORT).show() }
    }

    // ---------------- Burbuja y calibración ----------------

    private fun showBubble() {
        val dp = resources.displayMetrics.density
        val pad = (10 * dp).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xAA000000.toInt())
        }
        fun item(t: String) = TextView(this).apply {
            text = t; textSize = 20f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; setPadding(pad, pad, pad, pad)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 0; y = (150 * dp).toInt() }

        val drag = item("✥").apply {
            var dx = 0f; var dy = 0f; var sx = 0; var sy = 0
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = sx + (e.rawX - dx).toInt(); lp.y = sy + (e.rawY - dy).toInt()
                        wm.updateViewLayout(layout, lp)
                    }
                }
                true
            }
        }
        val toggle = item("▶").apply { setOnClickListener { toggleRun() } }
        toggleBtn = toggle
        val calib = item("⛶").apply { setOnClickListener { calibrate() } }
        val shot = item("📷").apply { setOnClickListener { dumpNext = true } }
        val close = item("✕").apply { setOnClickListener { stopSelf() } }
        listOf(drag, toggle, calib, shot, close).forEach { layout.addView(it) }
        bubble = layout
        wm.addView(layout, lp)
    }

    private fun toggleRun() {
        running = !running
        lost = 0
        toggleBtn?.post { toggleBtn?.text = if (running) "■" else "▶" }
        if (!running) setHold(false)
    }

    private fun calibrate() {
        if (running) toggleRun()
        val picker = object : View(this@CaptureService) {
            var sx = 0f; var sy = 0f; var ex = 0f; var ey = 0f
            val stroke = Paint().apply { color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 4f }
            val label = Paint().apply { color = Color.WHITE; textSize = 44f }
            override fun onDraw(c: Canvas) {
                c.drawColor(0x66000000)
                c.drawText("Dibuja un recuadro de punta a punta de la pista de la barra", 40f, 90f, label)
                c.drawText("(un poco más alto que la barra, sin pasarte de los extremos)", 40f, 150f, label)
                c.drawRect(min(sx, ex), min(sy, ey), max(sx, ex), max(sy, ey), stroke)
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ex = sx; ey = sy }
                    MotionEvent.ACTION_MOVE -> { ex = e.rawX; ey = e.rawY }
                    MotionEvent.ACTION_UP -> {
                        ex = e.rawX; ey = e.rawY
                        if (abs(ex - sx) > 40 && abs(ey - sy) > 10 && scrW > 0 && scrH > 0) {
                            prefs.edit()
                                .putFloat("rx0", min(sx, ex) / scrW).putFloat("rx1", max(sx, ex) / scrW)
                                .putFloat("ry0", min(sy, ey) / scrH).putFloat("ry1", max(sy, ey) / scrH)
                                .apply()
                            Toast.makeText(context, "Región guardada", Toast.LENGTH_SHORT).show()
                        }
                        runCatching { wm.removeView(this) }
                    }
                }
                invalidate()
                return true
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(picker, lp)
    }

    override fun onDestroy() {
        running = false
        setHold(false)
        runCatching { bubble?.let { wm.removeView(it) } }
        runCatching { vd?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        thread.quitSafely()
        super.onDestroy()
    }
}
