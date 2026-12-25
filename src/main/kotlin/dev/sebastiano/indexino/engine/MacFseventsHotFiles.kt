package dev.sebastiano.indexino.engine

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Optional, bounded early flush hints. Only FSEvents supplies paths and refresh epochs. */
internal class MacFseventsHotFiles(
    root: Path,
    private val onFlush: () -> Unit,
) : AutoCloseable {
    private val root = root.toAbsolutePath().normalize()
    private val realRoot = this.root.toRealPath()
    private val closed = AtomicBoolean()
    private val lock = Any()
    private val pending = ArrayDeque<Path>()
    private val queue = call(KQUEUE)
    private val wakeArena = Arena.ofShared()
    private val wakeEvent = wakeArena.allocate(EVENT_SIZE, 8)
    private var active = true
    private val files = LinkedHashMap<Path, FileWatch>()
    private val parents = mutableMapOf<Path, ParentWatch>()
    private val fileTokens = mutableMapOf<Long, Path>()
    private val parentTokens = mutableMapOf<Long, Path>()
    private var nextToken = 1L
    private var flushAtNanos = 0L
    private val worker = Thread(::run, "indexino-hot-files").apply { isDaemon = true }

    init {
        try {
            check(queue >= 0 && call(FCNTL, queue, F_SETFD, FD_CLOEXEC) >= 0) {
                "Cannot open a close-on-exec kqueue"
            }
            event(wakeEvent, USER_ID, FILTER_USER, EV_ADD or EV_CLEAR, 0, 0)
            check(call(KEVENT, queue, wakeEvent, 1, NULL, 0, NULL) == 0) {
                "Cannot register kqueue wake filter"
            }
            worker.start()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            closeFd(queue)
            wakeArena.close()
            throw failure
        }
    }

    /** Called only for a source identified by a real FSEvents callback. Never blocks on a flush. */
    fun observe(path: Path) {
        val source = path.toAbsolutePath().normalize()
        if (!source.startsWith(root) || source == root) return
        val actual = realRoot.resolve(root.relativize(source))
        synchronized(lock) {
            if (closed.get() || !active) return
            pending.remove(actual)
            if (pending.size == MAX_FILES) pending.removeFirst()
            pending.addLast(actual)
            trigger()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var interrupted = Thread.interrupted()
        try {
            synchronized(lock) { if (active) trigger() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLOSE_WAIT_SECONDS)
            while (worker.isAlive && System.nanoTime() < deadline) {
                try {
                    worker.join(CLOSE_RETRY_MILLIS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            check(!worker.isAlive) { "Hot-file worker did not stop; FSEvents stream must stay live" }
            wakeArena.close()
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun run() {
        try {
            Arena.ofConfined().use { arena ->
                val change = arena.allocate(EVENT_SIZE, 8)
                val events = arena.allocate(EVENT_SIZE * MAX_EVENTS, 8)
                val timeout = arena.allocate(TIMESPEC_SIZE, 8)
                val callState = arena.allocate(Linker.Option.captureStateLayout())
                while (!closed.get()) {
                    drainObservations(change)
                    if (!closed.get()) {
                        waitAndDispatch(change, events, timeout, callState)
                        flushIfDue()
                    }
                }
            }
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            if (!closed.get()) System.err.println("Indexino hot-file hints disabled: ${failure.message}")
        } finally {
            files.values.forEach { closeFd(it.fd) }
            parents.values.forEach { closeFd(it.fd) }
            synchronized(lock) {
                active = false
                pending.clear()
                closeFd(queue)
            }
        }
    }

    private fun waitAndDispatch(
        change: MemorySegment,
        events: MemorySegment,
        timeout: MemorySegment,
        callState: MemorySegment,
    ) {
        val wait =
            if (flushAtNanos == 0L) NULL
            else timeout.also { segment ->
                val remaining = (flushAtNanos - System.nanoTime()).coerceAtLeast(0L)
                segment.set(ValueLayout.JAVA_LONG, 0, remaining / NANOS_PER_SECOND)
                segment.set(ValueLayout.JAVA_LONG, 8, remaining % NANOS_PER_SECOND)
            }
        var count: Int
        do {
            count = call(KEVENT_WAIT, callState, queue, NULL, 0, events, MAX_EVENTS, wait)
        } while (
            count < 0 && callState.get(ValueLayout.JAVA_INT, ERRNO_OFFSET) == EINTR && !closed.get()
        )
        if (closed.get()) return
        check(count >= 0) {
            "kqueue wait failed: errno=${callState.get(ValueLayout.JAVA_INT, ERRNO_OFFSET)}"
        }
        repeat(count) { index ->
            val offset = index.toLong() * EVENT_SIZE
            val filter = events.get(ValueLayout.JAVA_SHORT, offset + FILTER_OFFSET).toInt()
            val flags = events.get(ValueLayout.JAVA_SHORT, offset + FLAGS_OFFSET).toInt()
            check(flags and EV_ERROR == 0) { "kqueue filter error" }
            val token = events.get(ValueLayout.JAVA_LONG, offset + UDATA_OFFSET)
            val notes = events.get(ValueLayout.JAVA_INT, offset + FFLAGS_OFFSET)
            when (filter) {
                FILTER_VNODE -> handleVnode(token, notes, change)
                FILTER_USER -> Unit
            }
        }
    }

    private fun flushIfDue() {
        if (flushAtNanos != 0L && System.nanoTime() >= flushAtNanos && !closed.get()) {
            flushAtNanos = 0L
            onFlush()
        }
    }

    private fun drainObservations(change: MemorySegment) {
        val observed = synchronized(lock) { pending.toList().also { pending.clear() } }
        observed.forEach { path ->
            files.remove(path)?.let { existing ->
                files[path] = existing // Only real FSEvents observations update recency.
                return@forEach
            }
            val parentPath = path.parent ?: return@forEach
            if (files.size == MAX_FILES) remove(files.keys.first())
            val parent = parents[parentPath] ?: armParent(parentPath, change) ?: return@forEach
            files[path] = FileWatch(parentPath)
            parent.children.add(path)
            reconcile(path, change, signal = false)
        }
    }

    private fun armParent(path: Path, change: MemorySegment): ParentWatch? {
        val before = identity(path, directory = true) ?: return null
        val fd = openPath(path)
        if (fd < 0) return null
        try {
            if (identity(path, directory = true) != before) return null
            val token = nextToken++
            register(fd, token, NOTE_WRITE or NOTE_DELETE or NOTE_RENAME, change)
            return ParentWatch(fd, token).also { parent ->
                parents[path] = parent
                parentTokens[token] = path
            }
        } finally {
            if (path !in parents) closeFd(fd)
        }
    }

    private fun handleVnode(token: Long, notes: Int, change: MemorySegment) {
        fileTokens[token]?.let { path ->
            if (notes and (NOTE_WRITE or NOTE_EXTEND) != 0) scheduleFlush()
            if (notes and (NOTE_DELETE or NOTE_RENAME) != 0) reconcile(path, change, signal = true)
            return
        }
        val parentPath = parentTokens[token] ?: return // A closed FD can still have queued events.
        val parent = parents[parentPath] ?: return
        if (notes and (NOTE_DELETE or NOTE_RENAME) != 0) {
            parent.children.toList().forEach(::remove)
        } else if (notes and NOTE_WRITE != 0) {
            parent.children.toList().forEach { reconcile(it, change, signal = true) }
        }
    }

    private fun reconcile(path: Path, change: MemorySegment, signal: Boolean) {
        val watch = files[path] ?: return
        val current = identity(path, directory = false)
        if (watch.key == current && (current == null || watch.fd >= 0)) return
        val previous = watch.key
        if (watch.fd >= 0) {
            fileTokens.remove(watch.token)
            closeFd(watch.fd)
            watch.fd = -1
        }
        watch.key = null
        if (current != null) {
            val fd = openPath(path)
            if (fd >= 0) {
                try {
                    if (identity(path, directory = false) == current) {
                        val token = nextToken++
                        register(fd, token, NOTE_WRITE or NOTE_EXTEND or NOTE_DELETE or NOTE_RENAME, change)
                        watch.fd = fd
                        watch.key = current
                        watch.token = token
                        fileTokens[token] = path
                    }
                } finally {
                    if (watch.fd != fd) closeFd(fd)
                }
            }
        }
        if (signal && previous != current) scheduleFlush()
    }

    private fun remove(path: Path) {
        val watch = files.remove(path) ?: return
        if (watch.fd >= 0) {
            fileTokens.remove(watch.token)
            closeFd(watch.fd)
        }
        val parent = parents[watch.parent] ?: return
        parent.children.remove(path)
        if (parent.children.isEmpty()) {
            parentTokens.remove(parent.token)
            parents.remove(watch.parent)
            closeFd(parent.fd)
        }
    }

    private fun identity(path: Path, directory: Boolean): Any? =
        runCatching {
                val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if ((if (directory) attributes.isDirectory else attributes.isRegularFile) &&
                    path.toRealPath() == path
                ) attributes.fileKey() else null
            }
            .getOrNull()

    private fun openPath(path: Path): Int =
        Arena.ofConfined().use { arena ->
            val bytes = (path.toString() + "\u0000").encodeToByteArray()
            val name = arena.allocate(bytes.size.toLong(), 1)
            name.asByteBuffer().put(bytes)
            call(OPEN, name, O_EVTONLY or O_CLOEXEC or O_NOFOLLOW_ANY)
        }

    private fun register(fd: Int, token: Long, notes: Int, change: MemorySegment) {
        event(change, fd.toLong(), FILTER_VNODE, EV_ADD or EV_CLEAR, notes, token)
        check(call(KEVENT, queue, change, 1, NULL, 0, NULL) == 0) { "kqueue vnode registration failed" }
    }

    private fun scheduleFlush() {
        if (flushAtNanos == 0L) flushAtNanos = System.nanoTime() + FLUSH_DELAY_NANOS
    }

    private fun trigger() {
        event(wakeEvent, USER_ID, FILTER_USER, 0, NOTE_TRIGGER, 0)
        if (call(KEVENT, queue, wakeEvent, 1, NULL, 0, NULL) < 0) active = false
    }

    private class FileWatch(val parent: Path) {
        var fd = -1
        var token = 0L
        var key: Any? = null
    }

    private class ParentWatch(val fd: Int, val token: Long) {
        val children = linkedSetOf<Path>()
    }

    private companion object {
        private const val MAX_FILES = 64
        private const val MAX_EVENTS = 64
        private const val EVENT_SIZE = 32L
        private const val TIMESPEC_SIZE = 16L
        private const val FILTER_OFFSET = 8L
        private const val FLAGS_OFFSET = 10L
        private const val FFLAGS_OFFSET = 12L
        private const val DATA_OFFSET = 16L
        private const val UDATA_OFFSET = 24L
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val FLUSH_DELAY_NANOS = 20_000_000L
        private const val CLOSE_WAIT_SECONDS = 10L
        private const val CLOSE_RETRY_MILLIS = 50L
        private const val USER_ID = 1L
        private const val FILTER_VNODE = -4
        private const val FILTER_USER = -10
        private const val EV_ADD = 0x1
        private const val EV_CLEAR = 0x20
        private const val EV_ERROR = 0x4000
        private const val NOTE_DELETE = 0x1
        private const val NOTE_WRITE = 0x2
        private const val NOTE_EXTEND = 0x4
        private const val NOTE_RENAME = 0x20
        private const val NOTE_TRIGGER = 0x01000000
        private const val O_EVTONLY = 0x00008000
        private const val O_CLOEXEC = 0x01000000
        private const val O_NOFOLLOW_ANY = 0x20000000
        private const val F_SETFD = 2
        private const val FD_CLOEXEC = 1
        private const val EINTR = 4

        private val NULL = MemorySegment.NULL
        private val LINKER = Linker.nativeLinker()
        private val LIBC = LINKER.defaultLookup()
        private val KQUEUE = handle("kqueue", FunctionDescriptor.of(ValueLayout.JAVA_INT))
        private val FCNTL =
            handle(
                "fcntl",
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                ),
            )
        private val OPEN =
            handle("open", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
        private val CLOSE =
            handle("close", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
        private val KEVENT_DESCRIPTOR =
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
            )
        private val KEVENT = handle("kevent", KEVENT_DESCRIPTOR)
        private val KEVENT_WAIT =
            LINKER.downcallHandle(
                LIBC.find("kevent").orElseThrow(),
                KEVENT_DESCRIPTOR,
                Linker.Option.captureCallState("errno"),
            )
        private val ERRNO_OFFSET =
            Linker.Option.captureStateLayout()
                .byteOffset(MemoryLayout.PathElement.groupElement("errno"))

        private fun handle(name: String, descriptor: FunctionDescriptor): MethodHandle =
            LINKER.downcallHandle(LIBC.find(name).orElseThrow(), descriptor)

        private fun call(handle: MethodHandle, vararg arguments: Any?): Int =
            handle.invokeWithArguments(*arguments) as Int

        private fun closeFd(fd: Int) {
            if (fd >= 0) call(CLOSE, fd)
        }

        private fun event(
            segment: MemorySegment,
            ident: Long,
            filter: Int,
            flags: Int,
            notes: Int,
            token: Long,
        ) {
            segment.set(ValueLayout.JAVA_LONG, 0, ident)
            segment.set(ValueLayout.JAVA_SHORT, FILTER_OFFSET, filter.toShort())
            segment.set(ValueLayout.JAVA_SHORT, FLAGS_OFFSET, flags.toShort())
            segment.set(ValueLayout.JAVA_INT, FFLAGS_OFFSET, notes)
            segment.set(ValueLayout.JAVA_LONG, DATA_OFFSET, 0L)
            segment.set(ValueLayout.JAVA_LONG, UDATA_OFFSET, token)
        }
    }
}
