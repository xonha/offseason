package app.localcache.server

import java.security.MessageDigest
import java.security.SecureRandom

/*
 * Who may open the admin pages: a PIN shown on the TV, exchanged for a random session.
 *
 * No Android here, so the rules are covered by plain JVM tests.
 */
class AdminAuth(
    private val now: () -> Long,
    private val random: SecureRandom = SecureRandom(),
) {
    sealed class Login {
        data class Ok(val token: String) : Login()
        object Wrong : Login()
        data class Locked(val retryInMs: Long) : Login()
    }

    private var failures = 0
    private var lockedUntil = 0L
    private val tokens = ArrayDeque<String>()

    /** Guesses are counted for everyone together: a new address or connection buys nothing. */
    @Synchronized
    fun login(pin: String, expected: String): Login {
        val wait = lockedUntil - now()
        if (wait > 0) return Login.Locked(wait)
        if (expected.isEmpty() || !same(pin, expected)) {
            failures++
            if (failures < FREE_FAILURES) return Login.Wrong
            // Doubles with every further miss until someone gets it right.
            val step = (failures - FREE_FAILURES).coerceAtMost(20)
            val lock = (FIRST_LOCK_MS shl step).coerceAtMost(MAX_LOCK_MS)
            lockedUntil = now() + lock
            return Login.Locked(lock)
        }
        failures = 0
        val bytes = ByteArray(TOKEN_BYTES).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        tokens.addLast(token)
        while (tokens.size > MAX_SESSIONS) tokens.removeFirst()
        return Login.Ok(token)
    }

    @Synchronized
    fun isValid(token: String?): Boolean {
        if (token.isNullOrEmpty()) return false
        // Compare against every session so the time taken says nothing about which one matched.
        return tokens.fold(false) { found, known -> same(token, known) or found }
    }

    companion object {
        private const val FREE_FAILURES = 5
        const val FIRST_LOCK_MS = 30_000L
        const val MAX_LOCK_MS = 60 * 60_000L
        private const val TOKEN_BYTES = 32
        private const val MAX_SESSIONS = 16

        fun newPin(random: SecureRandom = SecureRandom()): String =
            random.nextInt(1_000_000).toString().padStart(6, '0')

        /** What Stremio needs. Everything else, unknown paths included, takes a session. */
        fun isOpen(uri: String): Boolean =
            uri == "/manifest.json" || uri == "/health" ||
                uri.startsWith("/stream/") || uri.startsWith("/season/") || uri.startsWith("/video/") ||
                uri.startsWith("/follow/") || uri.startsWith("/unfollow/")

        /**
         * Browsers send Origin on every POST, so one that is not this server is another site
         * posting through the viewer's browser. Without the header there is no browser to abuse.
         */
        fun originAllowed(origin: String?, host: String?): Boolean {
            if (origin == null) return true
            if (host.isNullOrBlank()) return false
            return origin.equals("http://${host.trim()}", ignoreCase = true)
        }

        fun cookie(header: String?, name: String): String? =
            header?.split(';')
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith("$name=") }
                ?.substring(name.length + 1)

        /** Where to land after the login; never an address taken as given. */
        fun landing(next: String?): String = if (next == "/logs") "/logs" else "/settings"

        private fun same(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}
