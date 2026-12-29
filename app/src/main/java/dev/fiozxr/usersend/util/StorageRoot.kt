package dev.fiozxr.usersend.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Chooses the folder the FTP server exposes.
 *
 * With "All files access" (Android 11+) or READ_EXTERNAL_STORAGE (older
 * versions) the root is the shared storage root, so the FTP client can walk
 * the phone's file manager. Without that permission the app can only expose
 * its own external files folder.
 */
object StorageRoot {

    fun hasFullAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    @Suppress("DEPRECATION")
    fun resolve(context: Context): File {
        val shared = Environment.getExternalStorageDirectory()
        if (hasFullAccess(context) && shared != null && shared.isDirectory) return shared
        val appExternal = context.getExternalFilesDir(null)
        if (appExternal != null) {
            if (!appExternal.exists()) runCatching { appExternal.mkdirs() }
            if (appExternal.isDirectory) return appExternal
        }
        return context.filesDir
    }

    fun allFilesAccessIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            )
        }
    }
}
