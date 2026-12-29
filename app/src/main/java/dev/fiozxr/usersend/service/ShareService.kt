package dev.fiozxr.usersend.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import dev.fiozxr.usersend.DEFAULT_PORT
import dev.fiozxr.usersend.FtpRuntime
import dev.fiozxr.usersend.ServerRuntime
import dev.fiozxr.usersend.UsersendApplication
import dev.fiozxr.usersend.net.LAN_PROTOCOL
import dev.fiozxr.usersend.net.LanHost
import dev.fiozxr.usersend.net.LanIp
import dev.fiozxr.usersend.net.lanAppVersion
import dev.fiozxr.usersend.net.lanDeviceModel
import dev.fiozxr.usersend.net.shouldAutoAcceptLan
import dev.fiozxr.usersend.notif.Notifs
import dev.fiozxr.usersend.nsd.NsdDiscovery
import dev.fiozxr.usersend.server.FtpAuth
import dev.fiozxr.usersend.server.FtpServer
import dev.fiozxr.usersend.server.PairingAuth
import dev.fiozxr.usersend.server.ServerPolicy
import dev.fiozxr.usersend.server.UserSendServer
import dev.fiozxr.usersend.util.GallerySaver
import dev.fiozxr.usersend.util.StorageRoot

/**
 * Foreground service that hosts the embedded web server (and advertises it
 * over NSD). Started automatically whenever the app opens so the phone is
 * ready to receive and share on the local network; transfers survive the
 * user switching apps or locking the screen.
 */
class ShareService : Service() {

    private var server: UserSendServer? = null
    private var nsd: NsdDiscovery? = null
    private var ftpServer: FtpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifs.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFtp()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_FTP_APPROVE -> {
                resolveFtpApproval(intent, approved = true)
                return finishIfNotSharing()
            }
            ACTION_FTP_DECLINE -> {
                resolveFtpApproval(intent, approved = false)
                return finishIfNotSharing()
            }
            ACTION_FTP_STOP -> {
                stopFtp()
                return finishIfNotSharing()
            }
            ACTION_FTP_DISCONNECT -> {
                val id = intent.getStringExtra(EXTRA_FTP_CLIENT)
                if (!id.isNullOrBlank()) ftpServer?.disconnect(id)
                return finishIfNotSharing()
            }
        }
        val app = application as UsersendApplication
        // An explicit EXTRA_PORT (including 0 = ephemeral, used by tests) wins;
        // otherwise use the port chosen in Settings.
        val port = if (intent?.hasExtra(EXTRA_PORT) == true) {
            intent.getIntExtra(EXTRA_PORT, app.settings.current.port)
        } else {
            app.settings.current.port
        }
        if (intent?.action == ACTION_RESTART) {
            stopServerResources()
        }
        startServer(port)
        if (intent?.action == ACTION_FTP_START && ServerRuntime.state.value.running) startFtp()
        return START_STICKY
    }

    /** Keeps the service alive only while the HTTP server/NSD is still sharing. */
    private fun finishIfNotSharing(): Int {
        if (ServerRuntime.state.value.running) return START_STICKY
        stopSelf()
        return START_NOT_STICKY
    }

    private fun startServer(port: Int) {
        if (server != null) return
        val app = application as UsersendApplication
        val store = app.store
        val alias = app.settings.current.alias
        val deviceModel = lanDeviceModel()
        val version = lanAppVersion(this)
        val fingerprint = app.settings.deviceId
        // Fresh pairing code + empty session list for every sharing run.
        val pairing = PairingAuth()
        val policy = ServerPolicy(
            pairingRequired = { app.settings.current.requirePin },
            allowUpload = { session ->
                val s = app.settings.current
                !s.requirePin || s.quickSave || (s.quickSaveFavourites && session.favourite)
            },
            autoFinish = { app.settings.current.autoFinish },
            onUploaded = { files, actor ->
                val s = app.settings.current
                if (s.saveToHistory) {
                    files.forEach { f ->
                        app.history.add(
                            name = f.name,
                            size = f.length(),
                            at = f.lastModified(),
                            source = actor.label,
                            path = f.absolutePath,
                        )
                    }
                }
                if (s.saveMediaToGallery) {
                    files.forEach { GallerySaver.save(this, it) }
                }
            },
            autoAcceptLan = { sender -> shouldAutoAcceptLan(app.settings.current, sender) },
        )
        fun newServer(bindPort: Int) = UserSendServer(
            this,
            store,
            alias,
            pairing,
            bindPort,
            policy,
            incoming = app.incoming,
            deviceModel = deviceModel,
            deviceVersion = version,
            fingerprint = fingerprint,
            hostsProvider = { nsd?.peers?.value?.map { it.toLanHost() } ?: emptyList() },
        )
        val txt = mapOf(
            "alias" to alias,
            "deviceModel" to deviceModel,
            "version" to version,
            "fingerprint" to fingerprint,
            "protocol" to LAN_PROTOCOL.toString(),
        )
        try {
            var srv = newServer(port)
            try {
                srv.start(10_000, false)
            } catch (e: Exception) {
                // Requested port busy → fall back to an ephemeral port.
                Log.w(TAG, "Port $port busy, falling back to ephemeral", e)
                srv.stop()
                srv = newServer(0)
                srv.start(10_000, false)
            }
            server = srv
            nsd = NsdDiscovery(this, "$alias-UserSend", srv.listeningPort, txt).also { it.start() }
            ServerRuntime.update {
                it.copy(
                    running = true,
                    ip = LanIp.find(),
                    port = srv.listeningPort,
                    auth = pairing,
                    deviceName = alias,
                    error = null,
                )
            }
            startForeground(Notifs.NOTIF_SERVICE, Notifs.serviceNotification(this, srv.listeningPort))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start server", e)
            ServerRuntime.update { it.copy(running = false, auth = null, error = e.message) }
            stopSelf()
        }
    }

    /** Android 15+ caps dataSync foreground services; stop cleanly when the system asks. */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    private fun startFtp() {
        if (ftpServer != null) return
        val auth = FtpAuth()
        fun newFtp(bindPort: Int) = FtpServer(
            rootProvider = { StorageRoot.resolve(this) },
            auth = auth,
            requestedPort = bindPort,
            onPendingApproval = { request ->
                runCatching {
                    val nm = getSystemService(NotificationManager::class.java) ?: return@runCatching
                    nm.notify(
                        Notifs.ftpRequestNotifId(request.id),
                        Notifs.ftpApproval(this, request.id, request.label, request.ip),
                    )
                }
            },
            onApprovalResolved = { request ->
                runCatching { Notifs.cancelFtpApproval(this, request.id) }
            },
        )
        try {
            var srv = newFtp(FtpServer.DEFAULT_FTP_PORT)
            try {
                srv.start()
            } catch (e: Exception) {
                Log.w(TAG, "FTP port ${FtpServer.DEFAULT_FTP_PORT} busy, falling back to ephemeral", e)
                srv.stop()
                srv = newFtp(0)
                srv.start()
            }
            ftpServer = srv
            val root = StorageRoot.resolve(this)
            FtpRuntime.update {
                FtpRuntime.FtpInfo(
                    running = true,
                    ip = LanIp.find(),
                    port = srv.listeningPort,
                    rootPath = root.absolutePath,
                    fullAccess = StorageRoot.hasFullAccess(this),
                    auth = auth,
                    error = null,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start FTP server", e)
            runCatching { auth.cancelPending() }
            FtpRuntime.update { FtpRuntime.FtpInfo(running = false, error = e.message) }
        }
    }

    private fun stopFtp() {
        val srv = ftpServer
        ftpServer = null
        if (srv != null) runCatching { srv.stop() }
        FtpRuntime.update { FtpRuntime.FtpInfo() }
    }

    private fun resolveFtpApproval(intent: Intent, approved: Boolean) {
        val id = intent.getStringExtra(EXTRA_FTP_REQUEST) ?: return
        val auth = ftpServer?.auth ?: FtpRuntime.state.value.auth
        if (auth != null) {
            if (approved) auth.approve(id) else auth.decline(id)
        }
        Notifs.cancelFtpApproval(this, id)
    }

    private fun stopServerResources() {
        server?.stop()
        server = null
        nsd?.stop()
        nsd = null
        ServerRuntime.update { it.copy(running = false, auth = null, error = null) }
    }

    override fun onDestroy() {
        stopFtp()
        stopServerResources()
        super.onDestroy()
    }

    private fun NsdDiscovery.Peer.toLanHost(): LanHost = LanHost(
        alias = displayName,
        host = host,
        port = port,
        deviceModel = deviceModel,
        version = version,
        fingerprint = fingerprint,
    )

    companion object {
        private const val TAG = "ShareService"
        const val ACTION_STOP = "dev.fiozxr.usersend.action.STOP"
        const val ACTION_RESTART = "dev.fiozxr.usersend.action.RESTART"
        const val ACTION_FTP_START = "dev.fiozxr.usersend.action.FTP_START"
        const val ACTION_FTP_STOP = "dev.fiozxr.usersend.action.FTP_STOP"
        const val ACTION_FTP_APPROVE = "dev.fiozxr.usersend.action.FTP_APPROVE"
        const val ACTION_FTP_DECLINE = "dev.fiozxr.usersend.action.FTP_DECLINE"
        const val ACTION_FTP_DISCONNECT = "dev.fiozxr.usersend.action.FTP_DISCONNECT"
        const val EXTRA_PORT = "port"
        const val EXTRA_FTP_REQUEST = "ftp_request"
        const val EXTRA_FTP_CLIENT = "ftp_client"

        /** Starts the server on the port from Settings (or [DEFAULT_PORT] if none). */
        fun start(context: Context) {
            val intent = Intent(context, ShareService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Starts the server on an explicit port (0 = ephemeral, used for tests). */
        fun start(context: Context, port: Int) {
            val intent = Intent(context, ShareService::class.java).putExtra(EXTRA_PORT, port)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ShareService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        /**
         * Restarts the server so changed settings (alias, port, ...) take effect.
         * Without [port] the current Settings port is used.
         */
        fun restart(context: Context, port: Int? = null) {
            val intent = Intent(context, ShareService::class.java).setAction(ACTION_RESTART)
            if (port != null) intent.putExtra(EXTRA_PORT, port)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Turns on the FTP server (runs inside the same foreground service). */
        fun startFtp(context: Context) {
            val intent = Intent(context, ShareService::class.java).setAction(ACTION_FTP_START)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Turns off the FTP server and drops its sessions. */
        fun stopFtp(context: Context) {
            val intent = Intent(context, ShareService::class.java).setAction(ACTION_FTP_STOP)
            context.startService(intent)
        }

        /** Kicks one approved FTP client. */
        fun disconnectFtp(context: Context, clientId: String) {
            val intent = Intent(context, ShareService::class.java)
                .setAction(ACTION_FTP_DISCONNECT)
                .putExtra(EXTRA_FTP_CLIENT, clientId)
            context.startService(intent)
        }
    }
}
