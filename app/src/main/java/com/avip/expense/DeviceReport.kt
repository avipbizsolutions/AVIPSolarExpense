package com.avip.expense

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Tells the office which app version this phone runs, the phone model and Android version, and which
 * permissions are granted, so the founders can see who needs an update or has switched something off.
 * Sent when the app opens: at once if anything changed, otherwise at most every six hours. Nothing else
 * about the phone is read.
 */
object DeviceReport {
    private const val PREFS = "device_report"
    @Volatile private var busy = false

    private fun has(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED

    private fun perms(c: Context): JSONObject {
        val fine = has(c, Manifest.permission.ACCESS_FINE_LOCATION)
        val o = JSONObject().put("location", fine).put("camera", has(c, Manifest.permission.CAMERA))
            .put("notifications", NotificationManagerCompat.from(c).areNotificationsEnabled())
            .put("battery", (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName))
            .put("updates", c.packageManager.canRequestPackageInstalls())
        return o
    }

    fun send(context: Context) {
        val c = context.applicationContext
        if (Session.token(c).isBlank() || busy) return
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = p.getString("id", null) ?: java.util.UUID.randomUUID().toString().also { p.edit().putString("id", it).apply() }
        Push.refresh(c)
        val body = JSONObject().put("installId", id).put("appVersion", Updater.currentVersionName(c))
            .put("model", listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.joinToString(" "))
            .put("android", Build.VERSION.RELEASE ?: "").put("perms", perms(c))
        // where Firebase reaches this phone, for push notifications
        Push.token(c).takeIf { it.isNotBlank() }?.let { body.put("push", it) }
        val sign = body.toString() + "|" + Session.token(c).hashCode()
        if (sign == p.getString("sent", "") && System.currentTimeMillis() - p.getLong("at", 0L) < 6 * 3_600_000L) return
        busy = true
        Thread {
            try {
                // a copy goes out: the call adds the login to what it sends, and that must not end up in the saved signature
                Api.call(c, "device", JSONObject(body.toString()))
                p.edit().putString("sent", sign).putLong("at", System.currentTimeMillis()).apply()
            } catch (_: Exception) { // no internet or not logged in: the next opening tries again
            } finally { busy = false }
        }.start()
    }
}
