package li.lyc.lzuapp.data.api

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shared by every jwqe read, login, retry and write, including manual evaluation. */
class EvalRequestGate(
    private val store: Store = MemoryStore(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class State(val readAt: Long = 0, val writeAt: Long = 0, val blockedUntil: Long = 0)
    interface Store {
        fun read(): State
        fun save(state: State)
    }
    private class MemoryStore : Store {
        private var state = State()
        override fun read() = state
        override fun save(state: State) { this.state = state }
    }
    private val mutex = Mutex()

    suspend fun <T> request(write: Boolean, block: () -> T): T = mutex.withLock {
        var state = store.read()
        if (state.blockedUntil > now()) throw EvalRateLimitedException(state.blockedUntil)
        delay(((if (write) state.writeAt else state.readAt) - now()).coerceAtLeast(0))
        // Persist the reservation before sending, so a restart cannot bypass spacing.
        fun reserve() {
            val time = now()
            state = state.copy(
                readAt = time + REQUEST_INTERVAL_MS,
                writeAt = time + REQUEST_INTERVAL_MS,
            )
            store.save(state)
        }
        reserve()
        try {
            block()
        } catch (e: EvalRateLimitedException) {
            state = state.copy(blockedUntil = maxOf(state.blockedUntil, e.until))
            store.save(state)
            throw e
        } finally {
            // Failed attempts consume the same budget; no burst after a slow response.
            reserve()
        }
    }

    companion object {
        const val REQUEST_INTERVAL_MS = 500L
    }
}

class EvalRateLimitedException(val until: Long) : Exception(
    "评教接口正在冷却，请在 ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(until))} 后手动重试",
)
