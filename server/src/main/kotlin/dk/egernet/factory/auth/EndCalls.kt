package dk.egernet.factory.auth

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What to call when a web session ends or a computer is forgotten: closes the sockets opened with it. */
class EndCalls {
    private val calls = ConcurrentHashMap<UUID, MutableSet<() -> Unit>>()

    /** Calls [close] when [id] ends, at once if it is no longer [alive]. Close the answer when the socket is gone. */
    fun add(id: UUID, alive: () -> Boolean, close: () -> Unit): AutoCloseable {
        calls.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it += close } }
        // Ended between the check of the request and here: nobody else will call it.
        if (!alive()) ended(id)
        return AutoCloseable { calls.computeIfPresent(id) { _, set -> set.apply { remove(close) }.takeIf { it.isNotEmpty() } } }
    }

    fun ended(id: UUID) {
        calls.remove(id)?.forEach { runCatching(it) }
    }
}
