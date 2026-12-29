package dev.fiozxr.usersend.notif

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import dev.fiozxr.usersend.MainActivity
import dev.fiozxr.usersend.R
import dev.fiozxr.usersend.service.ShareService

object Notifs {

    const val CHANNEL_SERVICE = "service"
    const val CHANNEL_TRANSFER = "transfer"
    const val CHANNEL_TRANSFER_APPROVAL = "transfers-approval"
    const val CHANNEL_FTP = "ftp"
    const val NOTIF_SERVICE = 1
    const val NOTIF_DONE = 2

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Sharing service", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps the local web server alive while sharing"
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TRANSFER, "Transfers", NotificationManager.IMPORTANCE_DEFAULT),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TRANSFER_APPROVAL, "Transfer requests", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Approve or decline incoming files while the app is in the background"
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_FTP, "FTP connections", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Approve or decline new FTP connections"
            },
        )
    }

    fun serviceNotification(context: Context, port: Int, ftpPort: Int? = null): Notification {
        val openIntent = Intent(context, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            context, 0, openIntent, PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(context, ShareService::class.java).setAction(ShareService.ACTION_STOP)
        val stopPi = PendingIntent.getService(
            context, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE,
        )
        val statusText = if (ftpPort != null) {
            "Web :$port · FTP :$ftpPort · local network only"
        } else {
            "Sharing on port $port · local network only"
        }
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    fun transferDone(context: Context, title: String, text: String): Notification {
        val openPi = PendingIntent.getActivity(
            context,
            2,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .build()
    }

    fun transferRequestNotifId(requestId: String): Int =
        5000 + (requestId.hashCode() and 0x3fffffff)

    /**
     * Accept/Decline prompt for a pending incoming transfer (app-to-app or a
     * browser web upload). Shown on the high-importance channel so the owner
     * can answer while the app is minimised or the screen is locked; the
     * actions route into [ShareService], which resolves the same
     * [dev.fiozxr.usersend.server.IncomingTransfers] latch the in-app dialog uses.
     */
    fun transferApproval(
        context: Context,
        requestId: String,
        title: String,
        text: String,
    ): Notification {
        val notifId = transferRequestNotifId(requestId)
        val openPi = PendingIntent.getActivity(
            context,
            4,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val approveIntent = Intent(context, ShareService::class.java)
            .setAction(ShareService.ACTION_TRANSFER_APPROVE)
            .putExtra(ShareService.EXTRA_TRANSFER_REQUEST, requestId)
        val approvePi = PendingIntent.getService(
            context,
            notifId,
            approveIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val declineIntent = Intent(context, ShareService::class.java)
            .setAction(ShareService.ACTION_TRANSFER_DECLINE)
            .putExtra(ShareService.EXTRA_TRANSFER_REQUEST, requestId)
        val declinePi = PendingIntent.getService(
            context,
            notifId + 1,
            declineIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_TRANSFER_APPROVAL)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .addAction(0, "Accept", approvePi)
            .addAction(0, "Decline", declinePi)
            .build()
    }

    fun cancelTransferApproval(context: Context, requestId: String) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(transferRequestNotifId(requestId))
        }
    }

    fun ftpRequestNotifId(requestId: String): Int =
        1000 + (requestId.hashCode() and 0x3fffffff)

    /** Second-factor prompt: a client passed the number check and waits for approval. */
    fun ftpApproval(
        context: Context,
        requestId: String,
        label: String,
        ip: String,
    ): Notification {
        val notifId = ftpRequestNotifId(requestId)
        val openPi = PendingIntent.getActivity(
            context,
            3,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val approveIntent = Intent(context, ShareService::class.java)
            .setAction(ShareService.ACTION_FTP_APPROVE)
            .putExtra(ShareService.EXTRA_FTP_REQUEST, requestId)
        val approvePi = PendingIntent.getService(
            context,
            notifId,
            approveIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val declineIntent = Intent(context, ShareService::class.java)
            .setAction(ShareService.ACTION_FTP_DECLINE)
            .putExtra(ShareService.EXTRA_FTP_REQUEST, requestId)
        val declinePi = PendingIntent.getService(
            context,
            notifId + 1,
            declineIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_FTP)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle("FTP connection request")
            .setContentText("$label ($ip) wants to browse this phone's files")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .addAction(0, "Approve", approvePi)
            .addAction(0, "Decline", declinePi)
            .build()
    }

    fun cancelFtpApproval(context: Context, requestId: String) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(ftpRequestNotifId(requestId))
        }
    }
}
