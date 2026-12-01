package com.skianime.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/**
 * Receives the install session status. The system can ask the app to bring up
 * its confirmation screen, which has to be started from here.
 */
class InstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) return

        @Suppress("DEPRECATION")
        val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
        confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(confirmation) }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.skianime.app.INSTALL_STATUS"
    }
}
