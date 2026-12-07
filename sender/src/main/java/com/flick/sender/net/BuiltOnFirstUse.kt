package com.flick.sender.net

/**
 * A closeable resource that is built the first time something actually needs it.
 *
 * Exists for [ControlClient]'s Ktor client: its owner is constructed in
 * `Application.onCreate` on the main thread for every process start — launcher, boot
 * receiver, notification receivers — and most of those never dial a TV, so building the
 * client there paid for Ktor's plugin setup and slf4j's `ServiceLoader` scan for nothing.
 *
 * Thread-safe: concurrent first uses build once. [close] never builds just to close, and
 * a use after [close] fails rather than quietly building a client nobody will close.
 */
internal class BuiltOnFirstUse<T : Any>(
    private val build: () -> T,
    private val dispose: (T) -> Unit,
) {
    private val lock = Any()

    @Volatile private var value: T? = null
    private var closed = false

    /** Whether the resource exists right now. */
    val built: Boolean get() = value != null

    /** The resource, building it on this thread if this is the first use. */
    fun get(): T {
        value?.let { return it }
        synchronized(lock) {
            check(!closed) { "closed" }
            value?.let { return it }
            return build().also { value = it }
        }
    }

    /** Dispose of the resource if it was ever built; later [get] calls fail. */
    fun close() {
        val built = synchronized(lock) {
            closed = true
            value.also { value = null }
        }
        built?.let(dispose)
    }
}
