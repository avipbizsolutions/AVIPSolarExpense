package com.avip.expense

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Push notifications. The office sends a silent "look now" when something changed (a claim sent, approved,
 * sent back, paid); the phone then asks the office what is new for its own person and shows the usual
 * notification. The message itself carries no claim, name or amount. The 15-minute check stays as a fallback.
 */
object Push {
    private const val PREFS = "push"

    /** Where Firebase reaches this phone ("" until Firebase has given one, or in a build without Firebase). */
    fun token(c: Context): String = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", "") ?: ""

    fun save(c: Context, token: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("token", token).apply()
    }

    /** Asks Firebase for this phone's address; when it is new, the office is told with the next phone report. */
    fun refresh(context: Context) {
        val c = context.applicationContext
        try {
            if (FirebaseApp.getApps(c).isEmpty()) return // a build without the Firebase project file
            FirebaseMessaging.getInstance().token.addOnSuccessListener { t ->
                if (!t.isNullOrBlank() && t != token(c)) {
                    save(c, t)
                    DeviceReport.send(c)
                    // (a report may be on its way without the address: once more a little later, so one opening of the app is enough)
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ DeviceReport.send(c) }, 6000)
                }
            }
        } catch (_: Throwable) {
        }
    }
}

class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        Push.save(applicationContext, token)
        DeviceReport.send(applicationContext)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val c = applicationContext
        if (Session.token(c).isBlank()) return
        try {
            ApprovalAlerts.check(c)
        } catch (_: Throwable) {
            // no signal just now: the check runs as soon as the phone is online
            try {
                WorkManager.getInstance(c).enqueueUniqueWork("approval-alerts-now", ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<ApprovalAlerts.Worker>()
                        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
            } catch (_: Throwable) {
            }
        }
    }
}
