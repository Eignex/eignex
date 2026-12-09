package com.eignex.server

import com.eignex.klause.util.ExecutionControl
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal class OperationControl(private val job: Job) {
    val cancellation = ExecutionControl { !job.isActive }
    fun checkpoint() = job.ensureActive()
}

internal class OperationRunner(
    workers: Int = 2,
    queueCapacity: Int = 64,
    private val defaultTimeoutMillis: Long = 30_000,
    private val maxTimeoutMillis: Long = 300_000,
) : AutoCloseable {
    private val admission = Semaphore(workers + queueCapacity)
    private val threadNumber = AtomicInteger()
    private val executor = Executors.newFixedThreadPool(workers) { task ->
        Thread(task, "eignex-operation-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val lock = Any()
    private val active = mutableSetOf<Job>()
    private var closed = false

    /** Run [action] within [timeoutMillis], or the configured default when null. */
    suspend fun <T> run(timeoutMillis: Long? = null, action: suspend (OperationControl) -> T): T {
        val deadline = timeoutMillis ?: defaultTimeoutMillis
        require(deadline in 1..maxTimeoutMillis) { "timeoutMillis must be between 1 and $maxTimeoutMillis" }
        if (!admission.tryAcquire()) capacityExceeded()
        try {
            return withTimeout(deadline) {
                val job = currentCoroutineContext().job
                synchronized(lock) {
                    if (closed) capacityExceeded()
                    active += job
                }
                try {
                    withContext(dispatcher) {
                        val control = OperationControl(job)
                        control.checkpoint()
                        action(control)
                    }
                } finally {
                    synchronized(lock) { active.remove(job) }
                }
            }
        } finally {
            admission.release()
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            active.toList().forEach { it.cancel() }
            dispatcher.close()
        }
    }
}

internal interface ManagedResource : AutoCloseable {
    val type: String
    override fun close() = Unit
}

internal class ResourceStore<T : ManagedResource>(
    private val runner: OperationRunner,
    private val capacity: Int = 1000,
) : AutoCloseable {
    private class Entry<T : ManagedResource>(val id: UUID, val resource: T) {
        val mutex = Mutex()
        @Volatile var retired = false
        private var disposed = false

        fun dispose() {
            if (!disposed) {
                disposed = true
                resource.close()
            }
        }
    }

    private val lock = Any()
    private val entries = linkedMapOf<UUID, Entry<T>>()
    private var reserved = 0
    private var closed = false

    suspend fun create(
        timeoutMillis: Long? = null,
        persist: (UUID) -> Unit = {},
        factory: (OperationControl) -> T,
    ): ResourceInfo = runner.run(timeoutMillis) { control ->
        synchronized(lock) { if (closed || entries.size + reserved >= capacity) capacityExceeded() }
        val resource = factory(control)
        var registered = false
        try {
            control.checkpoint()
            val id = UUID.randomUUID()
            synchronized(lock) {
                if (closed || entries.size + reserved >= capacity) capacityExceeded()
                reserved++
            }
            try {
                persist(id)
                synchronized(lock) {
                    if (closed) capacityExceeded()
                    entries[id] = Entry(id, resource)
                    registered = true
                    ResourceInfo(id, resource.type)
                }
            } finally {
                synchronized(lock) { reserved-- }
            }
        } finally {
            if (!registered) resource.close()
        }
    }

    /** Register a resource rebuilt from storage under its stored identifier. */
    fun restore(id: UUID, resource: T) {
        synchronized(lock) {
            check(!closed && id !in entries) { "cannot restore resource $id" }
            entries[id] = Entry(id, resource)
        }
    }

    fun ids(): List<UUID> = synchronized(lock) { entries.keys.toList() }

    /**
     * Run a short read of [id] under its lock without taking a worker, so checkpoints don't
     * compete with requests for admission. Returns null when the resource is gone.
     */
    suspend fun <R> inspect(id: UUID, action: (T) -> R): R? {
        val entry = synchronized(lock) { entries[id] } ?: return null
        return entry.mutex.withLock { if (entry.retired) null else action(entry.resource) }
    }

    fun list(): List<ResourceInfo> = synchronized(lock) {
        entries.values.map { ResourceInfo(it.id, it.resource.type) }
    }

    suspend fun <R> access(id: UUID, timeoutMillis: Long? = null, action: (T, OperationControl) -> R): R {
        val entry = synchronized(lock) { entries[id] ?: notFound() }
        return runner.run(timeoutMillis) { control ->
            entry.mutex.withLock {
                try {
                    if (entry.retired) notFound()
                    control.checkpoint()
                    action(entry.resource, control)
                } finally {
                    if (entry.retired) entry.dispose()
                }
            }
        }
    }

    suspend fun delete(id: UUID, forget: () -> Unit = {}) {
        val entry = synchronized(lock) { entries[id] ?: notFound() }
        runner.run { _ ->
            entry.mutex.withLock {
                try {
                    if (entry.retired) notFound()
                    forget()
                    synchronized(lock) {
                        entry.retired = true
                        entries.remove(id)
                    }
                } finally {
                    if (entry.retired) entry.dispose()
                }
            }
        }
    }

    override fun close() {
        val retired = synchronized(lock) {
            closed = true
            entries.values.toList().also {
                it.forEach { entry -> entry.retired = true }
                entries.clear()
            }
        }
        for (entry in retired) {
            if (entry.mutex.tryLock()) {
                try { entry.dispose() } finally { entry.mutex.unlock() }
            }
        }
    }
}
