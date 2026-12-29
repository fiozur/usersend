package dev.fiozxr.usersend.server

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Small read-only FTP server for the local network.
 *
 * It exposes the directory returned by [rootProvider] (the phone's shared
 * storage when all-files access is granted, otherwise UserSend's own folder).
 * Every login must first pass the 3-digit number check and then be approved
 * by the phone owner through [auth]'s pending request (notification + in-app
 * dialog). Active mode (PORT/EPRT) is disabled to prevent FTP bounce attacks;
 * file writes are rejected — the server can list, download and seek/stream
 * media with REST + RETR.
 */
class FtpServer(
    private val rootProvider: () -> File,
    val auth: FtpAuth = FtpAuth(),
    private val requestedPort: Int = DEFAULT_FTP_PORT,
    private val onPendingApproval: (FtpAuth.PendingRequest) -> Unit = {},
    private val onApprovalResolved: (FtpAuth.PendingRequest) -> Unit = {},
) {
    private val running = AtomicBoolean(false)
    private val allSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val sessionsById = ConcurrentHashMap<String, FtpSession>()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile var listeningPort: Int = 0
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(requestedPort), 32)
        } catch (e: Exception) {
            running.set(false)
            runCatching { ss.close() }
            throw e
        }
        serverSocket = ss
        listeningPort = ss.localPort
        acceptThread = Thread({ acceptLoop(ss) }, "usersend-ftp-$listeningPort").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        auth.cancelPending()
        runCatching { serverSocket?.close() }
        serverSocket = null
        sessionsById.values.toList().forEach { runCatching { it.kick() } }
        sessionsById.clear()
        allSockets.toList().forEach { runCatching { it.close() } }
        allSockets.clear()
        listeningPort = 0
    }

    fun isRunning(): Boolean = running.get()

    /** Disconnects an approved client from the phone UI. */
    fun disconnect(clientId: String): Boolean {
        val session = sessionsById.remove(clientId) ?: return false
        auth.removeClient(clientId)
        runCatching { session.kick() }
        return true
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (e: SocketException) {
                break
            } catch (e: Exception) {
                if (!running.get()) break
                continue
            }
            allSockets += socket
            Thread({ handleClient(socket) }, "usersend-ftp-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val session = FtpSession(socket)
        try {
            session.run()
        } finally {
            allSockets -= socket
            session.cleanup()
        }
    }

    private inner class FtpSession(private val socket: Socket) {
        private val input: BufferedReader =
            BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        private val output: BufferedWriter =
            BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

        private val root: File = rootProvider().let { dir ->
            runCatching { dir.canonicalFile }.getOrDefault(dir).also {
                if (!it.exists()) runCatching { it.mkdirs() }
            }
        }
        private var currentPath: String = "/"
        private var user: String? = null
        private var authenticated = false
        private var clientId: String? = null
        private var client: FtpAuth.Client? = null
        @Volatile private var passive: ServerSocket? = null
        @Volatile private var dataSocket: Socket? = null
        private var restOffset = 0L
        @Volatile private var kicked = false
        private val cleanedUp = AtomicBoolean(false)

        fun run() {
            runCatching { socket.soTimeout = CONTROL_IDLE_TIMEOUT_MS }
            reply(220, "UserSend FTP ready - enter the highlighted number shown on the phone as password")
            while (!kicked) {
                val line = try {
                    input.readLine()
                } catch (e: SocketTimeoutException) {
                    runCatching { reply(421, "Idle timeout") }
                    break
                } catch (e: Exception) {
                    break
                } ?: break
                if (line.isEmpty()) continue
                val space = line.indexOf(' ')
                val cmd = if (space < 0) line.uppercase(Locale.US)
                else line.substring(0, space).uppercase(Locale.US)
                val arg = if (space < 0) "" else line.substring(space + 1)
                val keepGoing = try {
                    handle(cmd, arg)
                } catch (e: Exception) {
                    runCatching { reply(451, "Requested action aborted: ${e.message ?: "error"}") }
                    true
                }
                if (!keepGoing) break
            }
        }

        fun kick() {
            kicked = true
            runCatching { passive?.close() }
            passive = null
            runCatching { dataSocket?.close() }
            dataSocket = null
            runCatching { socket.close() }
            clientId?.let { id ->
                if (sessionsById[id] === this) sessionsById.remove(id)
                auth.removeClient(id)
            }
        }

        fun cleanup() {
            if (!cleanedUp.compareAndSet(false, true)) return
            kicked = true
            runCatching { passive?.close() }
            passive = null
            runCatching { dataSocket?.close() }
            dataSocket = null
            clientId?.let { id ->
                if (sessionsById[id] === this) sessionsById.remove(id)
                auth.removeClient(id)
            }
            runCatching { input.close() }
            runCatching { output.close() }
            runCatching { socket.close() }
        }

        // ------------------------------------------------------------ replies

        private fun reply(code: Int, text: String) {
            if (kicked) return
            runCatching {
                output.write("$code $text\r\n")
                output.flush()
            }
        }

        private fun replyMultiline(code: Int, lines: List<String>) {
            if (kicked) return
            runCatching {
                lines.forEachIndexed { index, line ->
                    val sep = if (index == lines.lastIndex) " " else "-"
                    output.write("$code$sep$line\r\n")
                }
                output.flush()
            }
        }

        // ------------------------------------------------------------ commands

        private fun handle(cmd: String, rawArg: String): Boolean {
            val arg = rawArg.trim()
            if (!authenticated) {
                return when (cmd) {
                    "USER" -> {
                        user = arg.take(64)
                        reply(331, "Password required")
                        false
                    }
                    "PASS" -> {
                        handlePass(arg)
                        false
                    }
                    "FEAT" -> {
                        sendFeatures()
                        false
                    }
                    "OPTS" -> {
                        handleOpts(arg)
                        false
                    }
                    "SYST" -> {
                        reply(215, "UNIX Type: L8")
                        false
                    }
                    "AUTH" -> {
                        reply(502, "TLS is not supported on local UserSend FTP")
                        false
                    }
                    "NOOP" -> {
                        reply(200, "OK")
                        false
                    }
                    "QUIT" -> {
                        reply(221, "Goodbye")
                        true
                    }
                    else -> {
                        reply(530, "Log in first with the number shown on the phone")
                        false
                    }
                }
            }

            return when (cmd) {
                "USER" -> {
                    user = arg.take(64)
                    reply(230, "Already logged in")
                    false
                }
                "PASS" -> {
                    reply(230, "Already logged in")
                    false
                }
                "SYST" -> {
                    reply(215, "UNIX Type: L8")
                    false
                }
                "FEAT" -> {
                    sendFeatures()
                    false
                }
                "OPTS" -> {
                    handleOpts(arg)
                    false
                }
                "CLNT" -> {
                    reply(200, "OK")
                    false
                }
                "NOOP" -> {
                    reply(200, "OK")
                    false
                }
                "QUIT" -> {
                    reply(221, "Goodbye")
                    true
                }
                "PWD", "XPWD" -> {
                    reply(257, "\"${escapeQuotes(currentPath)}\"")
                    false
                }
                "CWD", "XCWD" -> {
                    changeDir(rawArg)
                    false
                }
                "CDUP", "XCUP" -> {
                    changeDir("..")
                    false
                }
                "TYPE" -> {
                    when {
                        arg.startsWith("I", true) || arg.startsWith("A", true) || arg.startsWith("L 8", true) ->
                            reply(200, "Type set to $arg")
                        else -> reply(504, "Type not supported")
                    }
                    false
                }
                "MODE" -> {
                    if (arg.startsWith("S", true)) reply(200, "Mode set to S")
                    else reply(504, "Mode not supported")
                    false
                }
                "STRU" -> {
                    if (arg.startsWith("F", true)) reply(200, "Structure set to F")
                    else reply(504, "Structure not supported")
                    false
                }
                "PASV" -> {
                    enterPassive(extended = false)
                    false
                }
                "EPSV" -> {
                    enterPassive(extended = true)
                    false
                }
                "PORT", "EPRT" -> {
                    reply(502, "Active mode is disabled - use passive mode")
                    false
                }
                "REST" -> {
                    val offset = arg.trim().toLongOrNull()
                    if (offset == null || offset < 0) {
                        reply(501, "Invalid restart offset")
                    } else {
                        restOffset = offset
                        reply(350, "Restarting at $offset")
                    }
                    false
                }
                "SIZE" -> {
                    handleSize(rawArg)
                    false
                }
                "MDTM" -> {
                    handleMdtm(rawArg)
                    false
                }
                "MLST" -> {
                    handleMlst(rawArg)
                    false
                }
                "LIST" -> {
                    handleList(rawArg, ListMode.LIST)
                    false
                }
                "NLST" -> {
                    handleList(rawArg, ListMode.NLST)
                    false
                }
                "MLSD" -> {
                    handleList(rawArg, ListMode.MLSD)
                    false
                }
                "RETR" -> {
                    handleRetr(rawArg)
                    false
                }
                "ABOR" -> {
                    reply(225, "No transfer in progress")
                    false
                }
                "STOR", "STOU", "APPE", "DELE", "MKD", "XMKD", "RMD", "XRMD", "RNFR", "RNTO" -> {
                    reply(550, "FTP access is read-only")
                    false
                }
                "ALLO" -> {
                    reply(202, "Allocation not needed")
                    false
                }
                "HELP" -> {
                    reply(214, "USER PASS PWD CWD CDUP TYPE PASV EPSV LIST NLST MLSD RETR SIZE MDTM REST QUIT")
                    false
                }
                else -> {
                    reply(502, "Command not implemented")
                    false
                }
            }
        }

        private fun sendFeatures() {
            replyMultiline(
                211,
                listOf(
                    "Features:",
                    " UTF8",
                    " EPSV",
                    " PASV",
                    " REST STREAM",
                    " SIZE",
                    " MDTM",
                    " MLST type*;size*;modify*;",
                    "End",
                ),
            )
        }

        private fun handleOpts(arg: String) {
            if (arg.startsWith("UTF8", true)) reply(200, "UTF8 set to on")
            else reply(501, "Unsupported option")
        }

        private fun handlePass(password: String) {
            if (authenticated) {
                reply(230, "Already logged in")
                return
            }
            val ip = remoteIp()
            val label = labelFor(user)
            when (val check = auth.checkNumber(ip, label, password)) {
                FtpAuth.NumberResult.Invalid -> {
                    reply(501, "Enter the 3-digit number shown in the UserSend FTP screen")
                }
                FtpAuth.NumberResult.Blocked -> {
                    reply(421, "Blocked after 3 wrong numbers - unblock this device on the phone")
                }
                is FtpAuth.NumberResult.Wrong -> {
                    reply(530, "Wrong number - ${check.attemptsLeft} attempt(s) left; check the phone")
                }
                FtpAuth.NumberResult.Correct -> {
                    val result = auth.requestApproval(
                        ip = ip,
                        label = label,
                        onPending = onPendingApproval,
                        onResolved = onApprovalResolved,
                    )
                    when (result) {
                        is FtpAuth.ApprovalResult.Approved -> {
                            authenticated = true
                            client = result.client
                            clientId = result.client.id
                            sessionsById[result.client.id] = this
                            reply(230, "Login successful - ${root.name.ifBlank { "storage" }} is ready")
                        }
                        is FtpAuth.ApprovalResult.Declined -> {
                            reply(530, "Connection declined on the phone")
                        }
                        is FtpAuth.ApprovalResult.TimedOut -> {
                            reply(421, "Approval timed out - connect again")
                        }
                    }
                }
            }
        }

        private fun remoteIp(): String =
            runCatching { socket.inetAddress?.hostAddress }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"

        private fun labelFor(name: String?): String {
            val clean = name?.trim().orEmpty()
            return if (clean.isEmpty()) "FTP client" else "FTP · ${clean.take(40)}"
        }

        private fun escapeQuotes(path: String): String = path.replace("\"", "\"\"")

        // ------------------------------------------------------------ filesystem

        /**
         * Resolves an FTP path (absolute or relative to [currentPath]) inside
         * [root]. Returns null when the path tries to leave the root through
         * `..` or a symlink.
         */
        private fun resolve(raw: String): Pair<File, String>? {
            val cleaned = raw.trim().replace('\\', '/')
            if (cleaned.indexOf('\u0000') >= 0) return null
            val combined = if (cleaned.startsWith("/")) {
                cleaned
            } else {
                currentPath.trimEnd('/') + "/" + cleaned
            }
            val parts = ArrayList<String>()
            for (segment in combined.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                    else -> parts.add(segment)
                }
            }
            val target = if (parts.isEmpty()) root else File(root, parts.joinToString("/"))
            val canonical = runCatching { target.canonicalFile }.getOrNull() ?: return null
            val rootPath = root.path
            if (canonical.path != rootPath && !canonical.path.startsWith(rootPath + File.separator)) {
                return null
            }
            val relative = runCatching {
                canonical.relativeTo(root).path.replace(File.separatorChar, '/')
            }.getOrDefault("")
            val virtualPath = if (relative.isEmpty() || relative == ".") "/" else "/$relative"
            return canonical to virtualPath
        }

        private fun changeDir(rawArg: String) {
            val resolved = resolve(rawArg)
            if (resolved == null || !resolved.first.isDirectory) {
                reply(550, "No such directory")
                return
            }
            currentPath = resolved.second
            reply(250, "Directory changed to $currentPath")
        }

        private fun handleSize(rawArg: String) {
            val resolved = resolve(rawArg)
            if (resolved == null) {
                reply(550, "No such file")
                return
            }
            val file = resolved.first
            if (!file.isFile) {
                reply(550, "Not a regular file")
                return
            }
            reply(213, file.length().toString())
        }

        private fun handleMdtm(rawArg: String) {
            val resolved = resolve(rawArg)
            if (resolved == null || !resolved.first.exists()) {
                reply(550, "No such file")
                return
            }
            reply(213, formatMdtm(resolved.first.lastModified()))
        }

        private fun handleMlst(rawArg: String) {
            val resolved = resolve(rawArg.ifBlank { "." })
            if (resolved == null || !resolved.first.exists()) {
                reply(550, "No such file or directory")
                return
            }
            val (file, virtualPath) = resolved
            val facts = mlsxFacts(file)
            replyMultiline(250, listOf("Listing $virtualPath", " $facts $virtualPath", "End"))
        }

        // ------------------------------------------------------------ passive data

        private fun enterPassive(extended: Boolean) {
            closePassive()
            val ss = try {
                val local = socket.localAddress
                if (local != null) ServerSocket(0, 1, local) else ServerSocket(0)
            } catch (e: Exception) {
                reply(425, "Could not open a passive port")
                return
            }
            ss.soTimeout = DATA_ACCEPT_TIMEOUT_MS
            passive = ss
            val port = ss.localPort
            if (extended) {
                reply(229, "Entering Extended Passive Mode (|||$port|)")
                return
            }
            val addr = (socket.localAddress as? Inet4Address)?.address
            if (addr == null || addr.size != 4) {
                closePassive()
                reply(522, "Use EPSV - server address is not IPv4")
                return
            }
            val h1 = addr[0].toInt() and 0xff
            val h2 = addr[1].toInt() and 0xff
            val h3 = addr[2].toInt() and 0xff
            val h4 = addr[3].toInt() and 0xff
            val p1 = (port shr 8) and 0xff
            val p2 = port and 0xff
            reply(227, "Entering Passive Mode ($h1,$h2,$h3,$h4,$p1,$p2)")
        }

        private fun closePassive() {
            runCatching { passive?.close() }
            passive = null
        }

        private fun acceptData(ps: ServerSocket): Socket? {
            return try {
                ps.soTimeout = DATA_ACCEPT_TIMEOUT_MS
                val data = ps.accept()
                dataSocket = data
                data
            } catch (e: Exception) {
                null
            } finally {
                runCatching { ps.close() }
                if (passive === ps) passive = null
            }
        }

        private enum class ListMode { LIST, NLST, MLSD }

        private fun handleList(rawArg: String, mode: ListMode) {
            val targetArg = stripListFlags(rawArg)
            val resolved = resolve(targetArg.ifBlank { "." })
            if (resolved == null || !resolved.first.exists()) {
                reply(550, "No such file or directory")
                return
            }
            val target = resolved.first
            val ps = passive
            if (ps == null) {
                reply(425, "Use PASV or EPSV first")
                return
            }
            passive = null
            val entries: List<Pair<File, String>> = if (target.isDirectory) {
                target.listFiles()
                    ?.sortedBy { it.name.lowercase(Locale.US) }
                    ?.map { it to it.name }
                    ?: emptyList()
            } else {
                listOf(target to target.name)
            }
            reply(150, "Opening data connection")
            val data = acceptData(ps)
            if (data == null) {
                reply(425, "Data connection failed")
                return
            }
            try {
                data.use { sock ->
                    val out = BufferedOutputStream(sock.getOutputStream())
                    when (mode) {
                        ListMode.LIST -> entries.forEach { (file, name) ->
                            out.write(unixListLine(file, name).toByteArray(Charsets.UTF_8))
                        }
                        ListMode.NLST -> entries.forEach { (_, name) ->
                            out.write((name + "\r\n").toByteArray(Charsets.UTF_8))
                        }
                        ListMode.MLSD -> entries.forEach { (file, name) ->
                            out.write("${mlsxFacts(file)} $name\r\n".toByteArray(Charsets.UTF_8))
                        }
                    }
                    out.flush()
                }
                reply(226, "Directory send OK")
            } catch (e: Exception) {
                reply(426, "Connection closed; transfer aborted")
            } finally {
                dataSocket = null
            }
        }

        private fun stripListFlags(raw: String): String {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("-")) return trimmed
            val space = trimmed.indexOf(' ')
            return if (space < 0) "" else trimmed.substring(space + 1).trim()
        }

        private fun handleRetr(rawArg: String) {
            val resolved = resolve(rawArg)
            if (resolved == null) {
                reply(550, "No such file")
                return
            }
            val file = resolved.first
            if (!file.isFile) {
                reply(550, "Not a regular file")
                return
            }
            val ps = passive
            if (ps == null) {
                reply(425, "Use PASV or EPSV first")
                return
            }
            passive = null
            val offset = restOffset
            restOffset = 0L
            val source = try {
                FileInputStream(file)
            } catch (e: Exception) {
                runCatching { ps.close() }
                reply(550, "Could not open file")
                return
            }
            reply(
                150,
                if (offset > 0) "Opening data connection (resume at $offset)"
                else "Opening BINARY mode data connection for ${file.name} (${file.length()} bytes)",
            )
            val data = acceptData(ps)
            if (data == null) {
                runCatching { source.close() }
                reply(425, "Data connection failed")
                return
            }
            try {
                data.use { sock ->
                    val out = BufferedOutputStream(sock.getOutputStream())
                    if (offset > 0) skipFully(source, offset)
                    val buf = ByteArray(64 * 1024)
                    while (!kicked) {
                        val read = source.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
                client?.let { auth.log("download", it, "downloaded ${file.name} via FTP") }
                reply(226, "Transfer complete")
            } catch (e: Exception) {
                reply(426, "Connection closed; transfer aborted")
            } finally {
                dataSocket = null
                runCatching { source.close() }
            }
        }

        private fun skipFully(inputStream: InputStream, count: Long) {
            var left = count
            val buf = ByteArray(16 * 1024)
            while (left > 0) {
                val read = inputStream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (read < 0) break
                left -= read
            }
        }

        private fun unixListLine(file: File, name: String): String {
            val isDir = file.isDirectory
            val perms = if (isDir) "drwxr-xr-x" else "-r--r--r--"
            val size = if (isDir) 0L else file.length()
            val time = SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date(file.lastModified()))
            return "$perms 1 ftp ftp $size $time $name\r\n"
        }

        private fun mlsxFacts(file: File): String {
            val type = if (file.isDirectory) "dir" else "file"
            val modify = formatMdtm(file.lastModified())
            return if (file.isDirectory) {
                "type=$type;modify=$modify;"
            } else {
                "type=$type;size=${file.length()};modify=$modify;"
            }
        }

        private fun formatMdtm(timestamp: Long): String {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(timestamp))
        }
    }

    companion object {
        const val DEFAULT_FTP_PORT = 2121
        private const val CONTROL_IDLE_TIMEOUT_MS = 10 * 60 * 1000
        private const val DATA_ACCEPT_TIMEOUT_MS = 15 * 1000
    }
}
