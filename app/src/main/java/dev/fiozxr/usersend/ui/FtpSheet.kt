package dev.fiozxr.usersend.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.fiozxr.usersend.FtpRuntime
import dev.fiozxr.usersend.service.ShareService
import dev.fiozxr.usersend.server.FtpAuth
import dev.fiozxr.usersend.util.StorageRoot

/**
 * "FTP server" sheet: enable the phone as a local FTP server, see the
 * highlighted number to enter as the FTP password, approve/decline incoming
 * connections, and manage connected clients / blocked devices.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FtpSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val ftp by FtpRuntime.state.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var permissionTick by remember { mutableStateOf(0) }
    var startAfterGrant by remember { mutableStateOf(false) }
    val fullAccess = remember(permissionTick) { StorageRoot.hasFullAccess(context) }
    val root = remember(permissionTick) { StorageRoot.resolve(context) }

    val allFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        permissionTick++
        if (startAfterGrant && StorageRoot.hasFullAccess(context)) {
            ShareService.startFtp(context)
        }
        startAfterGrant = false
    }
    val readPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionTick++
        if (startAfterGrant && granted) ShareService.startFtp(context)
        startAfterGrant = false
    }
    val requestAccess: (Boolean) -> Unit = { startAfter ->
        startAfterGrant = startAfter
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                allFilesLauncher.launch(StorageRoot.allFilesAccessIntent(context))
            }.onFailure {
                runCatching {
                    allFilesLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }.onFailure {
                    Toast.makeText(
                        context,
                        "Open Settings → Special app access → All files access for UserSend",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        } else {
            readPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("FTP server", style = MaterialTheme.typography.titleLarge)
                        Text(
                            if (ftp.running) "FTP enabled · local network only"
                            else "Share this phone's files over FTP",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Close")
                    }
                }
            }

            val auth = ftp.auth
            if (!ftp.running) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("FTP enabled screen", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Turn this phone into a local FTP server so any FTP client on " +
                                    "the same Wi-Fi / hotspot can browse your files, download or stream them.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "Two-way auth is required: enter the highlighted 3-digit number " +
                                    "shown here as the FTP password, then approve or decline the " +
                                    "connection on this phone.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Filled.Folder,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Folder to share", style = MaterialTheme.typography.titleMedium)
                            }
                            Text(
                                root.absolutePath,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                            Text(
                                if (fullAccess) {
                                    "All-files access is granted — the FTP client can walk the " +
                                        "whole shared storage (internal storage)."
                                } else {
                                    "All-files access is not granted — only UserSend's own folder " +
                                        "is visible. Grant access to browse the whole device file manager."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (fullAccess) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.error,
                            )
                            if (!fullAccess) {
                                OutlinedButton(onClick = { requestAccess(false) }) {
                                    Text("Grant all-files access")
                                }
                            }
                        }
                    }
                }
                item {
                    Button(
                        onClick = {
                            if (fullAccess) ShareService.startFtp(context)
                            else requestAccess(true)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Enable FTP") }
                }
                if (!fullAccess) {
                    item {
                        TextButton(
                            onClick = { ShareService.startFtp(context) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Enable without full access") }
                    }
                }
                ftp.error?.let { error ->
                    item {
                        FtpNoticeCard(
                            title = "Could not start FTP",
                            text = error,
                            isError = true,
                        )
                    }
                }
            } else {
                item {
                    FtpEnabledCard(
                        ftp = ftp,
                        rootPath = root.absolutePath,
                        fullAccess = fullAccess,
                        onGrantAccess = { requestAccess(false) },
                    )
                }
                if (auth != null) {
                    item { FtpPairingCard(auth) }
                    item { FtpPendingCard(auth) }
                    item { FtpClientsCard(auth) }
                    item { FtpBlockedCard(auth) }
                }
                item {
                    OutlinedButton(
                        onClick = { ShareService.stopFtp(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Turn off FTP") }
                }
            }
        }
    }
}

@Composable
private fun FtpEnabledCard(
    ftp: FtpRuntime.FtpInfo,
    rootPath: String,
    fullAccess: Boolean,
    onGrantAccess: () -> Unit,
) {
    val context = LocalContext.current
    val link = if (!ftp.ip.isNullOrBlank() && ftp.port > 0) {
        "ftp://${ftp.ip}:${ftp.port}/"
    } else {
        null
    }
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(9.dp)
                        .background(Color(0xFF43A047), CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "FTP enabled",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (link != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        link,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.titleSmall,
                        fontFamily = FontFamily.Monospace,
                        textAlign = TextAlign.Center,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("UserSend FTP", link))
                            Toast.makeText(context, "FTP link copied", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Copy link") }
                }
            } else {
                Text(
                    "No LAN address — make sure Wi-Fi or hotspot is on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Wifi,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "Local network only · ${ftp.port}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "Root: $rootPath",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!fullAccess) {
                Text(
                    "Only UserSend's own folder is exposed. Grant all-files access and reconnect " +
                        "the FTP client to walk the whole device file manager.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(onClick = onGrantAccess) { Text("Grant all-files access") }
            } else {
                Text(
                    "All-files access is on — browsing the whole shared storage.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ftp.error?.let { error ->
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun FtpPairingCard(auth: FtpAuth) {
    val snapshot by auth.state.collectAsState()
    val challenge = snapshot.challenge
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "FTP password",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "In the FTP client enter the highlighted 3-digit number as the password " +
                    "(any username). Four numbers are shown; only the highlighted one works.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                challenge.options.forEachIndexed { index, value ->
                    val answer = index == challenge.answerIndex
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (answer) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            value,
                            modifier = Modifier.padding(vertical = 14.dp, horizontal = 4.dp),
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = if (answer) FontWeight.ExtraBold else FontWeight.Normal,
                            color = if (answer) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                "After the right number, this phone gets a notification and an in-app prompt " +
                    "to approve or decline the connection. The code changes after every attempt.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (snapshot.blocked.isNotEmpty()) {
                Text(
                    "${snapshot.blocked.size} blocked device(s) — unblock them below.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun FtpPendingCard(auth: FtpAuth) {
    val snapshot by auth.state.collectAsState()
    if (snapshot.pending.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Waiting for approval",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            snapshot.pending.forEach { request ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(request.label, fontWeight = FontWeight.Medium)
                    Text(
                        request.ip,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { auth.approve(request.id) }) { Text("Approve") }
                        OutlinedButton(onClick = { auth.decline(request.id) }) { Text("Decline") }
                    }
                }
            }
        }
    }
}

@Composable
private fun FtpClientsCard(auth: FtpAuth) {
    val snapshot by auth.state.collectAsState()
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Connected FTP clients",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${snapshot.clients.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (snapshot.clients.isEmpty()) {
                Text(
                    "No FTP clients connected yet. Open the FTP link on another device, " +
                        "enter the highlighted number as password and approve the request here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            snapshot.clients.forEach { client ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            client.label,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${client.ip} · ${timeOfDay(client.connectedAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(
                        onClick = { ShareService.disconnectFtp(context, client.id) },
                    ) { Text("Disconnect") }
                }
            }
            if (snapshot.activity.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    "Recent FTP activity",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                )
                snapshot.activity.take(5).forEach { activity ->
                    Text(
                        "${activityEmoji(activity.kind)} ${activity.text}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun FtpBlockedCard(auth: FtpAuth) {
    val snapshot by auth.state.collectAsState()
    if (snapshot.blocked.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Blocked devices",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            snapshot.blocked.forEach { client ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(client.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${client.ip} · blocked after 3 wrong numbers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { auth.unblock(client.ip) }) { Text("Unblock") }
                }
            }
            if (snapshot.blocked.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { auth.unblockAll() }) {
                        Text("Unblock all (${snapshot.blocked.size})")
                    }
                }
            }
        }
    }
}

@Composable
private fun FtpNoticeCard(
    title: String,
    text: String,
    isError: Boolean = false,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Global Approve / Decline prompt for FTP connections that passed the number check. */
@Composable
fun FtpApprovalDialog(auth: FtpAuth) {
    val snapshot by auth.state.collectAsState()
    val request = snapshot.pending.firstOrNull() ?: return
    AlertDialog(
        onDismissRequest = { auth.decline(request.id) },
        title = { Text("Allow FTP connection?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "${request.label} (${request.ip}) passed the number check and wants to " +
                        "browse this phone's files.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Approve to let this client browse, download and stream files over FTP, " +
                        "or decline to reject it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = { auth.approve(request.id) }) { Text("Approve") }
        },
        dismissButton = {
            TextButton(onClick = { auth.decline(request.id) }) { Text("Decline") }
        },
    )
}
