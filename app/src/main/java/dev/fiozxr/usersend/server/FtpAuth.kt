package dev.fiozxr.usersend.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Two-way authentication for the local FTP server.
 *
 * 1. The phone shows four 3-digit numbers with one highlighted. The FTP client
 *    must enter the highlighted number as its password (any username).
 * 2. After the right number, the phone gets a notification and an in-app
 *    prompt to Approve or Decline the connection. Only an approved connection
 *    is allowed to browse files.
 *
 * Like [PairingAuth], the challenge is global, rotates after every guess and
 * approval attempt, and an IP is blocked after [MAX_FAILURES] wrong numbers
 * until the phone owner unblocks it.
 */
class FtpAuth(
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val approvalTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    data class Challenge(
        val id: String,
        val options: List<String>,
        val answerIndex: Int,
    ) {
        val answer: String get() = options[answerIndex]
    }

    data class PendingRequest(
        val id: String,
        val ip: String,
        val label: String,
        val requestedAt: Long,
    )

    class Client internal constructor(
        val id: String,
        val label: String,
        val ip: String,
        val connectedAt: Long,
    ) {
        @Volatile var lastSeenAt: Long = connectedAt
    }

    data class BlockedClient(
        val ip: String,
        val label: String,
        val blockedAt: Long,
    )

    data class Activity(
        val id: Long,
        val at: Long,
        val kind: String,
        val text: String,
    )

    data class Snapshot(
        val challenge: Challenge,
        val pending: List<PendingRequest> = emptyList(),
        val clients: List<Client> = emptyList(),
        val blocked: List<BlockedClient> = emptyList(),
        val activity: List<Activity> = emptyList(),
    )

    sealed class NumberResult {
        data object Correct : NumberResult()
        data class Wrong(val attemptsLeft: Int) : NumberResult()
        data object Blocked : NumberResult()
        data object Invalid : NumberResult()
    }

    sealed class ApprovalResult {
        abstract val request: PendingRequest
        data class Approved(val client: Client, override val request: PendingRequest) : ApprovalResult()
        data class Declined(override val request: PendingRequest) : ApprovalResult()
        data class TimedOut(override val request: PendingRequest) : ApprovalResult()
    }

    private class Attempts(
        var failures: Int = 0,
        var label: String = "FTP client",
        var blockedAt: Long = 0,
    )

    private class Pending(
        val request: PendingRequest,
        val latch: CountDownLatch,
    ) {
        @Volatile var accepted: Boolean = false
        @Volatile var resolved: Boolean = false
    }

    private val lock = Any()
    private val attempts = HashMap<String, Attempts>()
    private val pending = LinkedHashMap<String, Pending>()
    private val clients = LinkedHashMap<String, Client>()
    private var nextActivityId = 1L

    private val _state = MutableStateFlow(
        Snapshot(challenge = newChallenge()),
    )
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    val currentChallenge: Challenge
        get() = _state.value.challenge

    // ---------------------------------------------------------- number check

    /** Checks the number entered as the FTP password. Does not create a session. */
    fun checkNumber(ip: String, label: String, input: String): NumberResult {
        val clean = input.trim()
        if (!THREE_DIGITS.matches(clean)) return NumberResult.Invalid
        val now = clock()
        synchronized(lock) {
            val att = attempts[ip]
            if (att != null && att.blockedAt > 0) {
                return NumberResult.Blocked
            }
            val current = _state.value.challenge
            if (clean == current.answer) {
                attempts.remove(ip)
                rotateLocked()
                return NumberResult.Correct
            }
            val a = att ?: Attempts().also { attempts[ip] = it }
            a.failures++
            a.label = label
            rotateLocked()
            if (a.failures >= MAX_FAILURES) {
                a.blockedAt = now
                logLocked(
                    "failed",
                    "$label ($ip) blocked after $MAX_FAILURES wrong FTP numbers — unblock in FTP settings",
                    now,
                )
                publishLocked()
                return NumberResult.Blocked
            }
            logLocked("failed", "$label ($ip) entered a wrong FTP number", now)
            publishLocked()
            return NumberResult.Wrong(MAX_FAILURES - a.failures)
        }
    }

    fun isBlocked(ip: String): Boolean = synchronized(lock) {
        (attempts[ip]?.blockedAt ?: 0) > 0
    }

    fun unblock(ip: String): Boolean {
        synchronized(lock) {
            val att = attempts[ip] ?: return false
            if (att.blockedAt <= 0) return false
            attempts.remove(ip)
            publishLocked()
            logLocked("unblock", "unblocked ${att.label} ($ip) from FTP", clock())
            return true
        }
    }

    fun unblockAll(): Int {
        synchronized(lock) {
            val blocked = attempts.filterValues { it.blockedAt > 0 }
            if (blocked.isEmpty()) return 0
            blocked.keys.forEach { attempts.remove(it) }
            publishLocked()
            logLocked("unblock", "unblocked ${blocked.size} FTP device(s)", clock())
            return blocked.size
        }
    }

    // -------------------------------------------------------- second factor

    /**
     * Publishes a second-factor request and blocks up to [approvalTimeoutMs]
     * until the phone owner calls [approve] / [decline] (or sharing stops).
     * [onPending] runs once the request is visible in [state]; [onResolved]
     * runs when it is no longer waiting for an answer.
     */
    fun requestApproval(
        ip: String,
        label: String,
        onPending: (PendingRequest) -> Unit = {},
        onResolved: (PendingRequest) -> Unit = {},
    ): ApprovalResult {
        val (request, p) = synchronized(lock) {
            val pendingRequest = PendingRequest(
                id = newPendingIdLocked(),
                ip = ip.ifBlank { "unknown" },
                label = label.ifBlank { "FTP client" },
                requestedAt = clock(),
            )
            val entry = Pending(pendingRequest, CountDownLatch(1))
            pending[pendingRequest.id] = entry
            logLocked(
                "pair",
                "${pendingRequest.label} (${pendingRequest.ip}) passed the number check — waiting for approval",
                pendingRequest.requestedAt,
            )
            publishLocked()
            pendingRequest to entry
        }
        runCatching { onPending(request) }
        val answered = try {
            p.latch.await(approvalTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        val result: ApprovalResult
        synchronized(lock) {
            pending.remove(request.id)
            p.resolved = true
            val now = clock()
            result = when {
                p.accepted -> {
                    val client = createClientLocked(request.ip, request.label, now)
                    logLocked("pair", "${request.label} (${request.ip}) connected via FTP", now)
                    ApprovalResult.Approved(client, request)
                }
                !answered -> {
                    logLocked("failed", "${request.label} (${request.ip}) FTP approval timed out", now)
                    ApprovalResult.TimedOut(request)
                }
                else -> {
                    logLocked("failed", "${request.label} (${request.ip}) FTP connection declined", now)
                    ApprovalResult.Declined(request)
                }
            }
            publishLocked()
        }
        runCatching { onResolved(request) }
        return result
    }

    /** The phone owner approves a waiting connection. */
    fun approve(requestId: String): Boolean = respond(requestId, accepted = true)

    /** The phone owner declines a waiting connection. */
    fun decline(requestId: String): Boolean = respond(requestId, accepted = false)

    private fun respond(requestId: String, accepted: Boolean): Boolean {
        synchronized(lock) {
            val p = pending.remove(requestId) ?: return false
            if (p.resolved) return false
            p.resolved = true
            p.accepted = accepted
            p.latch.countDown()
            publishLocked()
            return true
        }
    }

    /** Releases every waiting connection (called when FTP is turned off). */
    fun cancelPending(): Int {
        synchronized(lock) {
            val waiting = pending.values.toList()
            pending.clear()
            waiting.forEach {
                it.resolved = true
                it.accepted = false
                it.latch.countDown()
            }
            if (waiting.isNotEmpty()) publishLocked()
            return waiting.size
        }
    }

    /** Forgets a disconnected FTP client. Called by [FtpServer] on socket close. */
    fun removeClient(clientId: String): Boolean {
        synchronized(lock) {
            val client = clients.remove(clientId) ?: return false
            publishLocked()
            logLocked("disconnect", "${client.label} (${client.ip}) disconnected from FTP", clock())
            return true
        }
    }

    fun clientConnected(clientId: String): Boolean = synchronized(lock) {
        clientId in clients
    }

    // ------------------------------------------------------------ activity

    /** Appends an activity-feed entry attributed to [client]. */
    fun log(kind: String, client: Client?, what: String) {
        synchronized(lock) {
            val who = if (client != null) "${client.label} (${client.ip}) " else ""
            logLocked(kind, who + what, clock())
        }
    }

    private fun logLocked(kind: String, text: String, now: Long) {
        val entry = Activity(nextActivityId++, now, kind, text)
        val updated = (listOf(entry) + _state.value.activity).take(ACTIVITY_LIMIT)
        _state.value = _state.value.copy(activity = updated)
    }

    // ------------------------------------------------------------ internals

    private fun createClientLocked(ip: String, label: String, now: Long): Client {
        var id: String
        do {
            id = hex(4)
        } while (clients.containsKey(id))
        val client = Client(id = id, label = label, ip = ip, connectedAt = now)
        clients[id] = client
        return client
    }

    private fun rotateLocked(): Challenge {
        val fresh = newChallenge()
        _state.value = _state.value.copy(challenge = fresh)
        return fresh
    }

    private fun publishLocked() {
        val pendingList = pending.values.map { it.request }
        val clientList = clients.values.toList()
        val blockedList = attempts.entries
            .filter { it.value.blockedAt > 0 }
            .map { BlockedClient(it.key, it.value.label, it.value.blockedAt) }
            .sortedBy { it.blockedAt }
        _state.value = _state.value.copy(
            pending = pendingList,
            clients = clientList,
            blocked = blockedList,
        )
    }

    private fun newPendingIdLocked(): String {
        var id: String
        do {
            id = hex(4)
        } while (pending.containsKey(id) || clients.containsKey(id))
        return id
    }

    private fun newChallenge(): Challenge {
        val pool = LinkedHashSet<Int>()
        while (pool.size < 4) pool.add(100 + random.nextInt(900))
        val numbers = pool.toMutableList()
        for (i in numbers.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = numbers[i]
            numbers[i] = numbers[j]
            numbers[j] = tmp
        }
        return Challenge(
            id = hex(4),
            options = numbers.map { it.toString() },
            answerIndex = random.nextInt(4),
        )
    }

    private fun hex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    companion object {
        const val MAX_FAILURES = 3
        const val ACTIVITY_LIMIT = 100
        const val DEFAULT_TIMEOUT_MS = 120_000L

        private val THREE_DIGITS = Regex("\\d{3}")
    }
}
