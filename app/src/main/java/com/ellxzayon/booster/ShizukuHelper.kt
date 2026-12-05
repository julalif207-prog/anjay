package com.ellxzayon.booster

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

object ShizukuHelper {

    const val REQUEST_CODE_SHIZUKU = 7001

    private var binderReady = false
    private var permissionGranted = false
    private var initialized = false
    private var statusCallback: ((ready: Boolean, granted: Boolean) -> Unit)? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        binderReady = true
        refreshPermissionState()
        notifyStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        binderReady = false
        permissionGranted = false
        notifyStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            permissionGranted = grantResult == PackageManager.PERMISSION_GRANTED
            notifyStatus()
        }
    }

    fun init(onStatusChanged: ((ready: Boolean, granted: Boolean) -> Unit)? = null) {
        statusCallback = onStatusChanged
        if (!initialized) {
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
                initialized = true
            } catch (_: Throwable) {
            }
        }
        binderReady = pingBinderSafe()
        refreshPermissionState()
        notifyStatus()
    }

    fun release() {
        statusCallback = null
        if (initialized) {
            try {
                Shizuku.removeBinderReceivedListener(binderReceivedListener)
                Shizuku.removeBinderDeadListener(binderDeadListener)
                Shizuku.removeRequestPermissionResultListener(permissionResultListener)
            } catch (_: Throwable) {
            }
            initialized = false
        }
    }

    private fun pingBinderSafe(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    private fun refreshPermissionState() {
        if (!binderReady) {
            permissionGranted = false
            return
        }
        permissionGranted = try {
            if (Shizuku.isPreV11()) {
                false
            } else {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun notifyStatus() {
        statusCallback?.invoke(binderReady, permissionGranted)
    }

    fun isServiceRunning(): Boolean {
        binderReady = pingBinderSafe()
        return binderReady
    }

    fun isPermissionGranted(): Boolean {
        binderReady = pingBinderSafe()
        refreshPermissionState()
        return binderReady && permissionGranted
    }

    fun requestPermissionIfNeeded(): Boolean {
        if (!isServiceRunning()) return false
        if (isPermissionGranted()) return true
        return try {
            if (!Shizuku.isPreV11()) {
                Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun runShellCommand(command: String): Result<String> {
        if (!isPermissionGranted()) {
            return Result.failure(IllegalStateException("Shizuku belum aktif atau belum di-authorize"))
        }
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val stdout = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val stderr = process.errorStream.bufferedReader().use { it.readText() }.trim()
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                Result.success(stdout)
            } else {
                Result.failure(RuntimeException(if (stderr.isNotEmpty()) stderr else "Exit code $exitCode"))
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun applySensitivitySmoothness(
        sensX: Int,
        sensY: Int,
        accelEnabled: Boolean,
        accelValue: Int,
        areaMode: String = "ALL"
    ): Result<String> {
        val gx = sensX.coerceIn(1, 20)
        val gy = sensY.coerceIn(1, 20)
        val acc = if (accelEnabled) accelValue.coerceIn(0, 20) else 0
        val mappedSpeed = (((gx + gy) / 2) - 10).coerceIn(-7, 7)
        val animScale = if (accelEnabled) "0.5" else "1.0"

        val cmd = buildString {
            append("settings put system pointer_speed $mappedSpeed 2>/dev/null || true; ")
            append("settings put global window_animation_scale $animScale 2>/dev/null || true; ")
            append("settings put global transition_animation_scale $animScale 2>/dev/null || true; ")
            append("settings put global animator_duration_scale $animScale 2>/dev/null || true; ")
            append("echo \"ellXzayon X=$gx/20 Y=$gy/20 ACC=$acc AREA=$areaMode\"")
        }
        return runShellCommand(cmd)
    }

    fun performSmartDragViaShizuku(
        pattern: String,
        startX: Int,
        startY: Int,
        dragPercent: Int = 45,
        hookOffsetX: Int = 95,
        enemySide: String = "CENTER",
        accelBoost: Int = 10
    ): Result<String> {
        val safeStartX = startX.coerceAtLeast(20)
        val safeStartY = startY.coerceAtLeast(100)
        val clampedPercent = dragPercent.coerceIn(10, 80)
        val percentRatio = clampedPercent / 100f
        val clampedAccel = accelBoost.coerceIn(0, 20)
        val accelScale = 0.90f + (clampedAccel / 20f) * 0.25f

        val safeDistY = (520f * percentRatio * accelScale).toInt().coerceIn(35, 680)
        val safeHookX = (hookOffsetX * (0.5f + percentRatio) * accelScale).toInt().coerceIn(15, 360)
        val topY = (safeStartY - safeDistY).coerceAtLeast(40)
        val sideShiftX = when (enemySide.uppercase()) {
            "LEFT" -> -safeHookX
            "RIGHT" -> safeHookX
            else -> 0
        }

        val cmd = if (pattern.equals("L", ignoreCase = true)) {
            val endX = (safeStartX + sideShiftX).coerceAtLeast(20)
            val upMs = (80 - (clampedAccel * 0.8f)).toInt().coerceIn(55, 90)
            val turnMs = (50 - (clampedAccel * 0.6f)).toInt().coerceIn(35, 60)
            "input swipe $safeStartX $safeStartY $safeStartX $topY $upMs && input swipe $safeStartX $topY $endX $topY $turnMs"
        } else {
            val midY = ((safeStartY + topY) / 2).coerceAtLeast(50)
            val midX = (safeStartX + (sideShiftX * 0.45f).toInt()).coerceAtLeast(20)
            val endX = (safeStartX + sideShiftX).coerceAtLeast(20)
            val seg1Ms = (65 - (clampedAccel * 0.8f)).toInt().coerceIn(45, 70)
            val seg2Ms = (75 - (clampedAccel * 0.8f)).toInt().coerceIn(50, 80)
            "input swipe $safeStartX $safeStartY $midX $midY $seg1Ms && input swipe $midX $midY $endX $topY $seg2Ms"
        }
        return runShellCommand(cmd)
    }
}
