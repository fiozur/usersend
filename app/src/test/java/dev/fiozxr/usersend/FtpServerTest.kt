package dev.fiozxr.usersend

import dev.fiozxr.usersend.server.FtpAuth
import dev.fiozxr.usersend.server.FtpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** End-to-end checks for the FTP server and its two-way approval auth. */
class FtpServerTest {

    private lateinit var root: File
    private lateinit var server: FtpServer
    private lateinit var auth: FtpAuth
    private val pendingEvents = CopyOnWriteArrayList<FtpAuth.PendingRequest>()
    private val resolvedEvents = CopyOnWriteArrayList<FtpAuth.PendingRequest>()

    @Before
    fun setUp() {
        root = File(System.getProperty("java.io.tmpdir"), "usersend-ftp-${UUID.randomUUID()}")
        assertTrue(root.mkdirs())
        File(root, "hello.txt").writeText("hello")
        File(root, "sub").mkdirs()
        File(root, "sub/inner.txt").writeText("inner")
        auth = FtpAuth(approvalTimeoutMs = 5_000)
        server = FtpServer(
            rootProvider = { root },
            auth = auth,
            requestedPort = 0,
            onPendingApproval = { pendingEvents += it },
            onApprovalResolved = { resolvedEvents += it },
        )
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        root.deleteRecursively()
    }

    private inner class Client : Closeable {
        val socket = Socket("127.0.0.1", server.listeningPort)
        private val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        private val writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)

        init {
            socket.soTimeout = 10_000
            assertTrue(readReply().startsWith("220"))
        }

        fun send(line: String) {
            writer.write("$line\r\n")
            writer.flush()
        }

        fun readLine(): String = reader.readLine() ?: error("FTP connection closed")

        fun readReply(): String {
            val first = readLine()
            if (first.length >= 4 && first[3] == '-') {
                val code = first.substring(0, 3)
                val all = StringBuilder(first)
                while (true) {
                    val next = readLine()
                    all.append('\n').append(next)
                    if (next.startsWith("$code ")) return all.toString()
                }
            }
            return first
        }

        fun command(line: String): String {
            send(line)
            return readReply()
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private fun awaitPending(): FtpAuth.PendingRequest {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            auth.state.value.pending.firstOrNull()?.let { return it }
            Thread.sleep(10)
        }
        error("FTP pending approval was not published")
    }

    private fun awaitClients(count: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (auth.state.value.clients.size == count) return
            Thread.sleep(10)
        }
        assertEquals(count, auth.state.value.clients.size)
    }

    private fun Client.beginLogin(user: String = "anonymous"): String {
        val userReply = command("USER $user")
        assertTrue(userReply.startsWith("331"))
        return auth.currentChallenge.answer
    }

    private fun Client.loginAndApprove(user: String = "anonymous"): String {
        val answer = beginLogin(user)
        send("PASS $answer")
        val pending = awaitPending()
        assertTrue(auth.approve(pending.id))
        val reply = readReply()
        assertTrue("expected 230 but got $reply", reply.startsWith("230"))
        return pending.id
    }

    private fun parsePasv(reply: String): Int {
        val match = Regex("\\((\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)\\)").find(reply)
            ?: error("Bad PASV reply: $reply")
        val values = match.groupValues.drop(1).map { it.toInt() }
        assertEquals(127, values[0])
        assertEquals(0, values[1])
        assertEquals(0, values[2])
        assertEquals(1, values[3])
        return values[4] * 256 + values[5]
    }

    private fun parseEpsv(reply: String): Int {
        val match = Regex("\\(\\|\\|\\|(\\d+)\\|").find(reply)
            ?: error("Bad EPSV reply: $reply")
        return match.groupValues[1].toInt()
    }

    @Test
    fun numberCheckThenApproveOrDecline() {
        Client().use { client ->
            val firstChallengeId = auth.currentChallenge.id
            val options = auth.currentChallenge.options
            assertEquals(4, options.size)

            val answer = client.beginLogin()
            val wrongNumber = if (answer == "000") "001" else "000"
            client.send("PASS $wrongNumber")
            val wrong = client.readReply()
            assertTrue("wrong number $wrongNumber must be rejected: $wrong", wrong.startsWith("530"))
            assertNotEquals(firstChallengeId, auth.currentChallenge.id)

            val nextAnswer = auth.currentChallenge.answer
            client.send("PASS $nextAnswer")
            val pending = awaitPending()
            assertTrue(pending.label.contains("anonymous"))
            assertTrue(pendingEvents.any { it.id == pending.id })
            assertTrue(auth.approve(pending.id))
            val ok = client.readReply()
            assertTrue("approved login must succeed: $ok", ok.startsWith("230"))
            assertEquals(1, auth.state.value.clients.size)
            awaitResolved(pending.id)
            assertEquals(1, resolvedEvents.count { it.id == pending.id })

            // Second client gets the right number but is declined on the phone.
            Client().use { other ->
                val otherAnswer = other.beginLogin("decline-me")
                other.send("PASS $otherAnswer")
                val waiting = awaitPending()
                assertTrue(auth.decline(waiting.id))
                val declined = other.readReply()
                assertTrue("declined login must fail: $declined", declined.startsWith("530"))
                assertEquals("declined client is not connected", 1, auth.state.value.clients.size)
            }
            assertEquals(221, client.command("QUIT").take(3).toInt())
        }
        awaitClients(0)
    }

    private fun awaitResolved(requestId: String) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (resolvedEvents.any { it.id == requestId }) return
            Thread.sleep(10)
        }
        error("onApprovalResolved was not called")
    }

    @Test
    fun threeWrongNumbersBlockTheIpUntilUnblocked() {
        Client().use { client ->
            client.beginLogin()
            repeat(3) { attempt ->
                // The challenge rotates after every guess, so pick a wrong
                // number against the latest challenge each time.
                val answer = auth.currentChallenge.answer
                val wrong = if (answer == "000") "001" else "000"
                client.send("PASS $wrong")
                val reply = client.readReply()
                if (attempt < 2) assertTrue(reply.startsWith("530"))
                else assertTrue("third wrong number blocks: $reply", reply.startsWith("421"))
            }
            assertTrue(auth.isBlocked("127.0.0.1"))
            assertEquals(1, auth.state.value.blocked.size)
        }
        Client().use { blocked ->
            blocked.beginLogin()
            val answer = auth.currentChallenge.answer
            blocked.send("PASS $answer")
            val reply = blocked.readReply()
            assertTrue("blocked client cannot log in even with the right number: $reply", reply.startsWith("421"))
            assertTrue(auth.state.value.clients.isEmpty())
        }
        assertTrue(auth.unblock("127.0.0.1"))
        Client().use { client ->
            client.loginAndApprove()
            assertEquals(1, auth.state.value.clients.size)
        }
        awaitClients(0)
    }

    @Test
    fun approvedClientCanBrowseDownloadResumeAndCannotWriteOrEscape() {
        Client().use { client ->
            client.loginAndApprove("file-manager")

            assertEquals("\"/\"", client.command("PWD").removePrefix("257 "))
            assertTrue(client.command("CWD sub").startsWith("250"))
            assertTrue(client.command("PWD").startsWith("257 \"/sub\""))
            assertTrue(client.command("CWD ..").startsWith("250"))
            assertTrue(client.command("PWD").startsWith("257 \"/\""))
            assertEquals("213 5", client.command("SIZE hello.txt"))
            assertTrue(Regex("213 \\d{14}").matches(client.command("MDTM hello.txt")))
            assertTrue(client.command("STOR new.txt").startsWith("550"))
            assertFalse(File(root, "new.txt").exists())

            // Path traversal is clamped inside the served root.
            assertTrue(client.command("SIZE ../etc/passwd").startsWith("550"))

            // PASV + LIST
            val pasvPort = parsePasv(client.command("PASV"))
            Socket("127.0.0.1", pasvPort).use { data ->
                client.send("LIST")
                assertTrue(client.readReply().startsWith("150"))
                val listing = data.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue(listing.contains("hello.txt"))
                assertTrue(listing.contains("sub"))
                assertTrue(client.readReply().startsWith("226"))
            }

            // EPSV + RETR
            val epsvPort = parseEpsv(client.command("EPSV"))
            Socket("127.0.0.1", epsvPort).use { data ->
                client.send("RETR hello.txt")
                assertTrue(client.readReply().startsWith("150"))
                val bytes = data.getInputStream().readBytes()
                assertEquals("hello", bytes.toString(Charsets.UTF_8))
                assertTrue(client.readReply().startsWith("226"))
            }

            // REST + RETR resumes from an offset (media seeking).
            assertTrue(client.command("REST 1").startsWith("350"))
            val resumePort = parsePasv(client.command("PASV"))
            Socket("127.0.0.1", resumePort).use { data ->
                client.send("RETR hello.txt")
                assertTrue(client.readReply().startsWith("150"))
                val bytes = data.getInputStream().readBytes()
                assertEquals("ello", bytes.toString(Charsets.UTF_8))
                assertTrue(client.readReply().startsWith("226"))
            }

            // Active mode is disabled to block FTP bounce.
            assertTrue(client.command("PORT 127,0,0,1,1,1").startsWith("502"))

            val clientId = auth.state.value.clients.single().id
            assertTrue(server.disconnect(clientId))
            awaitClients(0)
        }
    }

    @Test
    fun approvalTimeoutDeclinesAndCancelReleasesWaiters() {
        val shortAuth = FtpAuth(approvalTimeoutMs = 120)
        val timedOut = shortAuth.requestApproval("10.0.0.5", "FTP · timeout")
        assertTrue(timedOut is FtpAuth.ApprovalResult.TimedOut)

        val waitingAuth = FtpAuth(approvalTimeoutMs = 10_000)
        var result: FtpAuth.ApprovalResult? = null
        val thread = Thread {
            result = waitingAuth.requestApproval("10.0.0.6", "FTP · wait")
        }
        thread.start()
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && waitingAuth.state.value.pending.isEmpty()) {
            Thread.sleep(10)
        }
        assertNotNull(waitingAuth.state.value.pending.firstOrNull())
        assertEquals(1, waitingAuth.cancelPending())
        thread.join(3_000)
        assertTrue(result is FtpAuth.ApprovalResult.Declined)
    }
}
