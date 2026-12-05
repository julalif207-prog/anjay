package com.ellxzayon.booster

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat

class OverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var panelView: View? = null
    private var minimizeBarView: View? = null
    private var fireMarkerView: View? = null
    private var manualDragAssistView: View? = null

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var explicitStop = false

    // Kelicinan (Max 20 X & Y, Akselerasi default 10, Mode: ALL / RIGHT_AREA / FIRE_FOCUS)
    private var sensX = 10
    private var sensY = 10
    private var accelEnabled = true
    private var accelValue = 10
    private var sensAreaMode = "ALL"

    // Auto Drag (10% - 80%, pola J / L sesuai posisi musuh)
    private var autoDragEnabled = false
    private var dragPattern = "J"
    private var isAdjustingFireButton = false
    private var fireX = 1650
    private var fireY = 820
    private var dragPercent = 45
    private var hookOffsetX = 95
    private var dragIntervalMs = 850L
    private var lastManualAssistTime = 0L

    private val autoSides = listOf("CENTER", "RIGHT", "CENTER", "LEFT")
    private var sideStep = 0
    private var isExecutingSwipe = false

    private val prefs by lazy {
        getSharedPreferences("ellXzayon_prefs", Context.MODE_PRIVATE)
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!explicitStop && prefs.getBoolean("overlay_should_run", false)) {
                ensureViewAlive()
                handler.postDelayed(this, 4000L)
            }
        }
    }

    private val autoDragRunnable = object : Runnable {
        override fun run() {
            if (explicitStop || !autoDragEnabled) {
                isExecutingSwipe = false
                return
            }
            if (!isAdjustingFireButton && !isExecutingSwipe && ShizukuHelper.isPermissionGranted()) {
                val activeSide = autoSides[sideStep % autoSides.size]
                sideStep = (sideStep + 1) % autoSides.size
                val activeAccel = if (accelEnabled) accelValue else 0
                val sensYOffset = ((sensY - 10) / 2).coerceIn(-5, 5)
                val effectivePercent = (dragPercent + sensYOffset).coerceIn(10, 80)

                isExecutingSwipe = true
                Thread {
                    try {
                        ShizukuHelper.performSmartDragViaShizuku(
                            pattern = dragPattern,
                            startX = fireX,
                            startY = fireY,
                            dragPercent = effectivePercent,
                            hookOffsetX = hookOffsetX,
                            enemySide = activeSide,
                            accelBoost = activeAccel
                        )
                    } finally {
                        isExecutingSwipe = false
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
            }
            if (!explicitStop && autoDragEnabled) {
                handler.postDelayed(this, dragIntervalMs)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        explicitStop = false
        prefs.edit().putBoolean("overlay_should_run", true).apply()
        loadSavedConfig()
        startForegroundNotification()
        acquireWakeLock()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        ShizukuHelper.init { _, _ ->
            handler.post { updatePanelStatusText() }
        }

        showExpandedPanel()
        refreshFireMarkerOverlay()
        refreshManualDragAssistOverlay()
        updateAutoDragLoop()
        handler.postDelayed(watchdogRunnable, 4000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        explicitStop = false
        prefs.edit().putBoolean("overlay_should_run", true).apply()
        startForegroundNotification()
        ensureViewAlive()
        refreshFireMarkerOverlay()
        refreshManualDragAssistOverlay()
        updateAutoDragLoop()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!explicitStop && prefs.getBoolean("overlay_should_run", false)) {
            scheduleRestartAlarm()
        }
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt().coerceAtLeast(8)
    }

    private fun updateAutoDragLoop() {
        handler.removeCallbacks(autoDragRunnable)
        isExecutingSwipe = false
        if (autoDragEnabled && !explicitStop) {
            handler.post(autoDragRunnable)
        }
    }

    private fun ensureViewAlive() {
        if (panelView?.windowToken == null && minimizeBarView?.windowToken == null) {
            showExpandedPanel()
        }
    }

    private fun scheduleRestartAlarm() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val restartIntent = Intent(applicationContext, OverlayService::class.java)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_ONE_SHOT
            }
            val pi = PendingIntent.getService(applicationContext, 901, restartIntent, flags)
            am.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 1500L,
                pi
            )
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ellXzayon:KeepAlive").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun loadSavedConfig() {
        sensX = prefs.getInt("sens_x", 10).coerceIn(1, 20)
        sensY = prefs.getInt("sens_y", 10).coerceIn(1, 20)
        accelEnabled = prefs.getBoolean("accel_on", true)
        accelValue = prefs.getInt("accel_val", 10).coerceIn(0, 20)
        sensAreaMode = prefs.getString("sens_area_mode", "ALL") ?: "ALL"
        autoDragEnabled = prefs.getBoolean("auto_drag", false)
        dragPattern = if ((prefs.getString("drag_pattern", "J") ?: "J").equals("L", true)) "L" else "J"
        fireX = prefs.getInt("fire_x", 1650)
        fireY = prefs.getInt("fire_y", 820)
        dragPercent = prefs.getInt("drag_percent", 45).coerceIn(10, 80)
        hookOffsetX = prefs.getInt("hook_offset_x", 95)
        dragIntervalMs = prefs.getLong("drag_interval_ms", 850L)
    }

    private fun saveConfig() {
        prefs.edit()
            .putInt("sens_x", sensX.coerceIn(1, 20))
            .putInt("sens_y", sensY.coerceIn(1, 20))
            .putBoolean("accel_on", accelEnabled)
            .putInt("accel_val", accelValue.coerceIn(0, 20))
            .putString("sens_area_mode", sensAreaMode)
            .putBoolean("auto_drag", autoDragEnabled)
            .putString("drag_pattern", dragPattern)
            .putInt("fire_x", fireX)
            .putInt("fire_y", fireY)
            .putInt("drag_percent", dragPercent.coerceIn(10, 80))
            .putInt("hook_offset_x", hookOffsetX)
            .putLong("drag_interval_ms", dragIntervalMs)
            .apply()
    }

    private fun areaLabel(): String {
        return when (sensAreaMode) {
            "RIGHT_AREA" -> "Area Kanan"
            "FIRE_FOCUS" -> "Fokus Tombol"
            else -> "Semua Layar"
        }
    }

    private fun updatePanelStatusText() {
        val tvSens = panelView?.findViewById<TextView>(R.id.tvSensInfo) ?: return
        val shizuku = if (ShizukuHelper.isPermissionGranted()) "Shizuku:OK" else "Shizuku:Auth"
        val shortArea = when (sensAreaMode) {
            "RIGHT_AREA" -> "Kanan"
            "FIRE_FOCUS" -> "Fokus"
            else -> "Semua"
        }
        tvSens.text = "X:$sensX/20 Y:$sensY/20 [$shortArea|$dragPattern ${dragPercent}%] | $shizuku"
    }

    private fun syncSensitivityToShizuku() {
        if (!ShizukuHelper.isPermissionGranted()) return
        val gx = sensX.coerceIn(1, 20)
        val gy = sensY.coerceIn(1, 20)
        val acc = if (accelEnabled) accelValue.coerceIn(0, 20) else 0
        val mode = sensAreaMode
        Thread {
            ShizukuHelper.applySensitivitySmoothness(gx, gy, accelEnabled, acc, mode)
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun resolveEnemySide(touchX: Float, touchY: Float): String {
        val dx = touchX - fireX.toFloat()
        return when {
            dx > 28f -> "RIGHT"
            dx < -28f -> "LEFT"
            else -> autoSides[sideStep++ % autoSides.size]
        }
    }

    private fun triggerManualDragAssist(enemySide: String) {
        if (!autoDragEnabled || isAdjustingFireButton || explicitStop) return
        if (!ShizukuHelper.isPermissionGranted()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastManualAssistTime < 220L || isExecutingSwipe) return
        lastManualAssistTime = now

        val activeAccel = if (accelEnabled) accelValue else 0
        val sensYOffset = ((sensY - 10) / 2).coerceIn(-5, 5)
        val effectivePercent = (dragPercent + sensYOffset).coerceIn(10, 80)

        isExecutingSwipe = true
        Thread {
            try {
                ShizukuHelper.performSmartDragViaShizuku(
                    pattern = dragPattern,
                    startX = fireX,
                    startY = fireY,
                    dragPercent = effectivePercent,
                    hookOffsetX = hookOffsetX,
                    enemySide = enemySide,
                    accelBoost = activeAccel
                )
            } finally {
                isExecutingSwipe = false
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun overlayParams(
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        gravity: Int = Gravity.TOP or Gravity.START,
        extraFlags: Int = 0
    ): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            width,
            height,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or extraFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            this.x = x
            this.y = y
        }
    }

    private fun showExpandedPanel() {
        removeViewSafe(minimizeBarView)
        minimizeBarView = null

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_panel, null)
        val params = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            70,
            140
        )

        val seekX = view.findViewById<SeekBar>(R.id.seekSensX)
        val seekY = view.findViewById<SeekBar>(R.id.seekSensY)
        val tvX = view.findViewById<TextView>(R.id.tvSensXLabel)
        val tvY = view.findViewById<TextView>(R.id.tvSensYLabel)
        val swAccel = view.findViewById<Switch>(R.id.swAccel)
        val swAutoDrag = view.findViewById<Switch>(R.id.swAutoDrag)
        val seekDragPct = view.findViewById<SeekBar>(R.id.seekDragPercent)
        val tvDragPct = view.findViewById<TextView>(R.id.tvDragPercentLabel)
        val btnArea = view.findViewById<Button>(R.id.btnAreaMode)
        val btnPatternJ = view.findViewById<Button>(R.id.btnPatternJ)
        val btnPatternL = view.findViewById<Button>(R.id.btnPatternL)
        val btnAdjust = view.findViewById<Button>(R.id.btnAdjustTarget)
        val btnMinimize = view.findViewById<Button>(R.id.btnMinimize)
        val btnClose = view.findViewById<Button>(R.id.btnCloseOverlay)
        val tvSens = view.findViewById<TextView>(R.id.tvSensInfo)

        seekX.max = 20
        seekY.max = 20
        seekX.progress = sensX.coerceIn(1, 20)
        seekY.progress = sensY.coerceIn(1, 20)
        tvX.text = "Kelicinan X (Max 20): $sensX"
        tvY.text = "Kelicinan Y (Max 20): $sensY"
        swAccel.isChecked = accelEnabled
        swAutoDrag.isChecked = autoDragEnabled

        seekDragPct.max = 70
        seekDragPct.progress = (dragPercent.coerceIn(10, 80) - 10)
        tvDragPct.text = "Drag: ${dragPercent}% (10%-80%)"
        btnArea.text = "Area: ${areaLabel()}"
        btnAdjust.text = if (isAdjustingFireButton) "Simpan Tombol Drag" else "Adjust Tombol Drag"
        updatePanelStatusText()

        btnArea.setOnClickListener {
            sensAreaMode = when (sensAreaMode) {
                "ALL" -> "RIGHT_AREA"
                "RIGHT_AREA" -> "FIRE_FOCUS"
                else -> "ALL"
            }
            btnArea.text = "Area: ${areaLabel()}"
            saveConfig()
            updatePanelStatusText()
            syncSensitivityToShizuku()
        }

        seekX.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                sensX = progress.coerceIn(1, 20)
                tvX.text = "Kelicinan X (Max 20): $sensX"
                saveConfig()
                updatePanelStatusText()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { syncSensitivityToShizuku() }
        })

        seekY.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                sensY = progress.coerceIn(1, 20)
                tvY.text = "Kelicinan Y (Max 20): $sensY"
                saveConfig()
                updatePanelStatusText()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { syncSensitivityToShizuku() }
        })

        swAccel.setOnCheckedChangeListener { _, isChecked ->
            accelEnabled = isChecked
            saveConfig()
            syncSensitivityToShizuku()
        }

        swAutoDrag.setOnCheckedChangeListener { _, isChecked ->
            autoDragEnabled = isChecked
            saveConfig()
            refreshManualDragAssistOverlay()
            updateAutoDragLoop()
            updatePanelStatusText()
        }

        seekDragPct.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                dragPercent = (progress + 10).coerceIn(10, 80)
                tvDragPct.text = "Drag: ${dragPercent}% (10%-80%)"
                saveConfig()
                updatePanelStatusText()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnPatternJ.setOnClickListener {
            dragPattern = "J"
            saveConfig()
            updatePanelStatusText()
        }

        btnPatternL.setOnClickListener {
            dragPattern = "L"
            saveConfig()
            updatePanelStatusText()
        }

        btnAdjust.setOnClickListener {
            isAdjustingFireButton = !isAdjustingFireButton
            updateAutoDragLoop()
            btnAdjust.text = if (isAdjustingFireButton) "Simpan Tombol Drag" else "Adjust Tombol Drag"
            if (!isAdjustingFireButton) saveConfig()
            refreshFireMarkerOverlay()
            refreshManualDragAssistOverlay()
        }

        tvSens.setOnClickListener {
            if (!ShizukuHelper.isServiceRunning()) {
                Toast.makeText(this, "Daemon Shizuku belum jalan", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ShizukuHelper.isPermissionGranted()) {
                ShizukuHelper.requestPermissionIfNeeded()
                return@setOnClickListener
            }
            syncSensitivityToShizuku()
            Toast.makeText(this, "Kelicinan X:$sensX/20 Y:$sensY/20 diterapkan", Toast.LENGTH_SHORT).show()
        }

        btnMinimize.setOnClickListener { showMinimizeBarAtBottom() }
        btnClose.setOnClickListener {
            explicitStop = true
            prefs.edit().putBoolean("overlay_should_run", false).apply()
            isExecutingSwipe = false
            handler.removeCallbacks(autoDragRunnable)
            stopSelf()
        }

        var initX = 0
        var initY = 0
        var downX = 0f
        var downY = 0f
        view.findViewById<TextView>(R.id.tvHeader).setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x; initY = params.y; downX = event.rawX; downY = event.rawY; true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - downX).toInt()
                    params.y = initY + (event.rawY - downY).toInt()
                    windowManager?.updateViewLayout(view, params); true
                }
                else -> false
            }
        }

        removeViewSafe(panelView)
        windowManager?.addView(view, params)
        panelView = view
    }

    private fun refreshFireMarkerOverlay() {
        removeViewSafe(fireMarkerView)
        fireMarkerView = null

        val sizePx = dpToPx(46)
        val touchFlags = if (isAdjustingFireButton) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val marker = View(this).apply {
            setBackgroundResource(R.drawable.bg_marker_ring)
            alpha = if (isAdjustingFireButton) 0.85f else 0.45f
        }
        val params = overlayParams(sizePx, sizePx, fireX, fireY, Gravity.TOP or Gravity.START, touchFlags)

        if (isAdjustingFireButton) {
            var initX = 0; var initY = 0; var downX = 0f; var downY = 0f
            marker.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x; initY = params.y; downX = event.rawX; downY = event.rawY; true
                    }
                    MotionEvent.ACTION_MOVE -> {
                                                params.x = (initX + (event.rawX - downX).toInt()).coerceAtLeast(0)
                        params.y = (initY + (event.rawY - downY).toInt()).coerceAtLeast(0)
                        fireX = params.x; fireY = params.y
                        windowManager?.updateViewLayout(v, params); true
                    }
                    else -> false
                }
            }
        }

        windowManager?.addView(marker, params)
        fireMarkerView = marker
    }

    private fun refreshManualDragAssistOverlay() {
        removeViewSafe(manualDragAssistView)
        manualDragAssistView = null
        if (!autoDragEnabled || isAdjustingFireButton || explicitStop) return

        val zoneSize = dpToPx(130)
        val probe = View(this).apply {
            alpha = 0f
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                    triggerManualDragAssist(resolveEnemySide(event.rawX, event.rawY))
                }
                false
            }
        }
        val params = overlayParams(
            zoneSize,
            zoneSize,
            (fireX - zoneSize / 3).coerceAtLeast(0),
            (fireY - zoneSize / 3).coerceAtLeast(0),
            Gravity.TOP or Gravity.START,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        )
        windowManager?.addView(probe, params)
        manualDragAssistView = probe
    }

    private fun showMinimizeBarAtBottom() {
        removeViewSafe(panelView)
        panelView = null
        removeViewSafe(minimizeBarView)

        val bar = View(this).apply { setBackgroundResource(R.drawable.bg_minimize_bar) }
        val params = overlayParams(
            dpToPx(110),
            dpToPx(6),
            0,
            dpToPx(14),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )

        var downX = 0f; var downY = 0f; var initY = params.y; var moved = false
        bar.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY; initY = params.y; moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (downY - event.rawY).toInt()
                    if (kotlin.math.abs(dy) > 10 || kotlin.math.abs(event.rawX - downX) > 10f) moved = true
                    params.y = (initY + dy).coerceIn(dpToPx(6), dpToPx(180))
                    windowManager?.updateViewLayout(v, params); true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) showExpandedPanel()
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(bar, params)
        minimizeBarView = bar
    }

    private fun removeViewSafe(v: View?) {
        if (v != null && v.windowToken != null) {
            try { windowManager?.removeView(v) } catch (_: Exception) {}
        }
    }

    private fun startForegroundNotification() {
        val channelId = "ellXzayon_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "ellXzayon Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("ellXzayon Aktif")
            .setContentText("Ketuk garis kecil di bawah untuk membuka panel")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
        startForeground(1, notif)
    }

    override fun onDestroy() {
        isExecutingSwipe = false
        handler.removeCallbacks(watchdogRunnable)
        handler.removeCallbacks(autoDragRunnable)
        ShizukuHelper.release()
        releaseWakeLock()
        removeViewSafe(panelView)
        removeViewSafe(minimizeBarView)
        removeViewSafe(fireMarkerView)
        removeViewSafe(manualDragAssistView)
        if (!explicitStop && prefs.getBoolean("overlay_should_run", false)) {
            scheduleRestartAlarm()
        }
        super.onDestroy()
    }
}
