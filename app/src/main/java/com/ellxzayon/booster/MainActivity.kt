package com.ellxzayon.booster

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject

data class GameItem(val name: String, val packageName: String)

class MainActivity : AppCompatActivity() {

    private val defaultGames = listOf(
        GameItem("Free Fire", "com.dts.freefireth"),
        GameItem("Free Fire MAX", "com.dts.freefiremax"),
        GameItem("Mobile Legends", "com.mobile.legends"),
        GameItem("PUBG Mobile", "com.tencent.ig"),
        GameItem("Roblox", "com.roblox.client")
    )

    private val prefs by lazy {
        getSharedPreferences("ellXzayon_games", Context.MODE_PRIVATE)
    }

    private lateinit var tvShizukuStatus: TextView
    private lateinit var adapter: ArrayAdapter<String>
    private val displayedGames = mutableListOf<GameItem>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        val btnAuth = findViewById<Button>(R.id.btnAuthShizuku)
        val btnOverlay = findViewById<Button>(R.id.btnToggleOverlay)
        val btnAddGame = findViewById<Button>(R.id.btnAddGame)
        val listView = findViewById<ListView>(R.id.listGames)

        ShizukuHelper.init { _, _ ->
            runOnUiThread { refreshShizukuStatus() }
        }
        refreshShizukuStatus()

        btnAuth.setOnClickListener {
            if (!ShizukuHelper.isServiceRunning()) {
                Toast.makeText(this, "Jalankan daemon Shizuku dulu", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ShizukuHelper.isPermissionGranted()) {
                ShizukuHelper.requestPermissionIfNeeded()
            } else {
                Toast.makeText(this, "Shizuku sudah di-authorize", Toast.LENGTH_SHORT).show()
            }
            refreshShizukuStatus()
        }

        btnOverlay.setOnClickListener {
            if (hasOverlayPermission()) startOverlay() else openOverlayPermissionSettings()
        }

        btnAddGame.setOnClickListener { showAddGameDialog() }

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        listView.adapter = adapter
        refreshGameList()

        listView.setOnItemClickListener { _, _, position, _ ->
            val target = displayedGames[position]
            launchGameAndOverlay(target.packageName)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshShizukuStatus()
        refreshGameList()
    }

    override fun onDestroy() {
        ShizukuHelper.release()
        super.onDestroy()
    }

    private fun refreshShizukuStatus() {
        val running = ShizukuHelper.isServiceRunning()
        val granted = ShizukuHelper.isPermissionGranted()
        tvShizukuStatus.text = when {
            !running -> "Shizuku: Daemon mati"
            !granted -> "Shizuku: Aktif — ketuk Auth Shizuku"
            else -> "Shizuku: Authorized (OK)"
        }
    }

    private fun loadCustomGames(): MutableList<GameItem> {
        val raw = prefs.getString("custom_games_json", "[]") ?: "[]"
        val result = mutableListOf<GameItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name").trim()
                val pkg = obj.optString("packageName").trim()
                if (name.isNotEmpty() && pkg.isNotEmpty()) {
                    result.add(GameItem(name, pkg))
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun saveCustomGames(list: List<GameItem>) {
        val arr = JSONArray()
        list.forEach { item ->
            arr.put(JSONObject().apply {
                put("name", item.name)
                put("packageName", item.packageName)
            })
        }
        prefs.edit().putString("custom_games_json", arr.toString()).apply()
    }

    private fun showAddGameDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etName = EditText(this).apply { hint = "Nama Game (misal: Free Fire)" }
        val etPkg = EditText(this).apply { hint = "Package Name (misal: com.dts.freefireth)" }
        container.addView(etName)
        container.addView(etPkg)

        AlertDialog.Builder(this)
            .setTitle("Add Game")
            .setView(container)
            .setPositiveButton("Simpan") { _, _ ->
                val name = etName.text.toString().trim()
                val pkg = etPkg.text.toString().trim()
                if (name.isEmpty() || pkg.isEmpty()) {
                    Toast.makeText(this, "Nama dan package wajib diisi", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val custom = loadCustomGames()
                custom.removeAll { it.packageName.equals(pkg, ignoreCase = true) }
                custom.add(GameItem(name, pkg))
                saveCustomGames(custom)
                refreshGameList()
                Toast.makeText(this, "$name ditambahkan", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun refreshGameList() {
        val combined = LinkedHashMap<String, GameItem>()
        (defaultGames + loadCustomGames()).forEach { item ->
            combined[item.packageName] = item
        }
        val installed = combined.values.filter { isPackageInstalled(packageManager, it.packageName) }
        displayedGames.clear()
        val listToShow = if (installed.isNotEmpty()) installed else combined.values.toList()
        displayedGames.addAll(listToShow)

        adapter.clear()
        adapter.addAll(listToShow.map { "${it.name} (${it.packageName})" })
        adapter.notifyDataSetChanged()
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return try {
            pm.getPackageInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun launchGameAndOverlay(packageName: String) {
        if (!hasOverlayPermission()) {
            openOverlayPermissionSettings()
            return
        }
        startOverlay()
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        if (intent != null) startActivity(intent)
        else Toast.makeText(this, "Game tidak terpasang", Toast.LENGTH_SHORT).show()
    }

    private fun startOverlay() {
        val intent = Intent(this, OverlayService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun hasOverlayPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true
    }

    private fun openOverlayPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
    }
}
