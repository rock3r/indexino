package dev.sebastiano.indexino.topology.bazel

import dev.sebastiano.indexino.api.IndexScope
import dev.sebastiano.indexino.api.RefreshRequest
import dev.sebastiano.indexino.api.RefreshStopped
import dev.sebastiano.indexino.engine.IndexingCoordinator
import dev.sebastiano.indexino.model.IndexinoInternalApi
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.exists
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

@OptIn(IndexinoInternalApi::class)
class BazelProcessStopTest {
    @TempDir lateinit var workspace: Path

    @Test
    fun `role discovery does not launch a second query after interruption`() {
        val calls = AtomicInteger()
        try {
            assertThrows<InterruptedException> {
                BazelCodeRoleQuery.dependencySources("//invented:target", workspace) { _, _ ->
                    calls.incrementAndGet()
                    Thread.currentThread().interrupt()
                    BazelQueryOutcome(0, emptyList())
                }
            }
            assertEquals(1, calls.get())
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `stopped terminal follows direct client exit even while its output pipe is open`() {
        val unrelatedPidFile = workspace.resolve("unrelated.pid")
        val ownedPidFile = workspace.resolve("owned.pid")
        val published = AtomicBoolean()
        val cleaned = AtomicBoolean()
        var unrelatedProcess: Process? = null
        var unrelated: ProcessHandle? = null
        var owned: ProcessHandle? = null
        try {
            openReadinessSocket().use { unrelatedSocket ->
                val unrelatedCommand =
                    command("open-output", unrelatedPidFile, unrelatedSocket.localPort)
                unrelatedProcess =
                    ProcessBuilder(unrelatedCommand).directory(workspace.toFile()).start()
                unrelated = handleForPid(awaitPid(unrelatedSocket))
            }
            openReadinessSocket().use { ownedSocket ->
                val ownedCommand = command("open-output", ownedPidFile, ownedSocket.localPort)
                val operation =
                    IndexingCoordinator.start(
                        workspace,
                        RefreshRequest.forScope(IndexScope.bazel("//invented:target")),
                    ) { created ->
                        try {
                            LiveBazelProcessRunner.runCommand(ownedCommand, workspace)
                            created.publishIfActive { published.set(true) }
                        } catch (_: InterruptedException) {
                            Thread.interrupted()
                        } finally {
                            cleaned.set(true)
                        }
                    }
                owned = handleForPid(awaitPid(ownedSocket))
                operation.stop()
                val terminal = operation.terminalEvent.get(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertInstanceOf(RefreshStopped::class.java, terminal)
                assertFalse(checkNotNull(owned).isAlive)
                assertTrue(cleaned.get())
                assertFalse(published.get())
                assertTrue(checkNotNull(unrelated).isAlive)
            }
        } finally {
            forceTerminate(owned)
            forceTerminate(unrelated)
            unrelatedProcess?.destroyForcibly()
        }
    }

    @Test
    fun `interrupted process wait reaps client and restores interrupt without losing output`() {
        val outputOutcome =
            LiveBazelProcessRunner.runCommand(
                command("output", workspace.resolve("unused.pid")),
                workspace,
            )
        assertEquals(7, outputOutcome.exitCode)
        assertEquals(12_001, outputOutcome.lines.size)
        assertEquals("//invented:Source0.kt", outputOutcome.lines.first())
        assertEquals("diagnostic", outputOutcome.lines.last())

        val failure = AtomicReference<Throwable?>()
        val interrupted = AtomicBoolean()
        var owned: ProcessHandle? = null
        val worker =
            openReadinessSocket().use { socket ->
                val cmd =
                    command("closed-output", workspace.resolve("closed.pid"), socket.localPort)
                val thread =
                    Thread {
                            try {
                                LiveBazelProcessRunner.runCommand(cmd, workspace)
                            } catch (thrown: Throwable) {
                                failure.set(thrown)
                            } finally {
                                interrupted.set(Thread.currentThread().isInterrupted)
                            }
                        }
                        .apply {
                            isDaemon = true
                            start()
                        }
                owned = handleForPid(awaitPid(socket))
                thread.interrupt()
                thread
            }
        try {
            worker.join(WAIT_TIMEOUT_MILLIS)
            assertFalse(worker.isAlive)
            assertFalse(checkNotNull(owned).isAlive)
            assertInstanceOf(InterruptedException::class.java, failure.get())
            assertTrue(interrupted.get())
        } finally {
            forceTerminate(owned)
            worker.interrupt()
        }
    }

    @Test
    fun `running client reports its pid before the command completes`() {
        val started = CompletableFuture<Long>()
        val failure = AtomicReference<Throwable?>()
        var owned: ProcessHandle? = null
        val worker =
            openReadinessSocket().use { socket ->
                val cmd =
                    command("open-output", workspace.resolve("observed.pid"), socket.localPort)
                val thread =
                    Thread {
                            try {
                                LiveBazelProcessRunner.runCommand(
                                    cmd,
                                    workspace,
                                    onStarted = { pid -> started.complete(pid) },
                                )
                            } catch (thrown: Throwable) {
                                failure.set(thrown)
                            }
                        }
                        .apply {
                            isDaemon = true
                            start()
                        }
                owned = handleForPid(awaitPid(socket))
                assertEquals(
                    checkNotNull(owned).pid(),
                    started.get(PID_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                )
                assertTrue(thread.isAlive)
                thread
            }
        try {
            worker.interrupt()
            forceTerminate(owned)
            worker.join(WAIT_TIMEOUT_MILLIS)
            assertFalse(worker.isAlive)
            assertInstanceOf(InterruptedException::class.java, failure.get())
        } finally {
            forceTerminate(owned)
            worker.interrupt()
        }
    }

    @Test
    fun `command deadline terminates its direct client before reporting timeout`() {
        val startedHandle = CompletableFuture<ProcessHandle>()
        val failure = AtomicReference<Throwable?>()
        val pidFile = workspace.resolve("deadline.pid")
        val cmd = command("open-output", pidFile)
        val worker =
            Thread {
                    try {
                        LiveBazelProcessRunner.runCommand(
                            cmd,
                            workspace,
                            timeoutMillis = DEADLINE_TIMEOUT_MILLIS,
                            onStarted = { pid -> startedHandle.complete(handleForPid(pid)) },
                        )
                    } catch (thrown: Throwable) {
                        failure.set(thrown)
                    }
                }
                .apply {
                    isDaemon = true
                    start()
                }
        try {
            worker.join(SHORT_JOIN_MILLIS)
            assertFalse(worker.isAlive)
            assertInstanceOf(TimeoutException::class.java, failure.get())
            val handle = startedHandle.getNow(null)
            if (handle != null) {
                assertFalse(handle.isAlive)
            } else if (pidFile.exists()) {
                assertFalse(handleForPid(pidFile.toFile().readText().trim().toLong()).isAlive)
            }
        } finally {
            startedHandle.getNow(null)?.let(::forceTerminate)
            worker.interrupt()
        }
    }

    @Test
    fun `availability interruption propagates instead of reporting unavailable`() {
        val failure = AtomicReference<Throwable?>()
        var owned: ProcessHandle? = null
        val worker =
            openReadinessSocket().use { socket ->
                val cmd = command("closed-output", workspace.resolve("avail.pid"), socket.localPort)
                val thread =
                    Thread {
                            try {
                                BazelTopology.isBazelAvailable(workspace, cmd)
                            } catch (thrown: Throwable) {
                                failure.set(thrown)
                            }
                        }
                        .apply {
                            isDaemon = true
                            start()
                        }
                owned = handleForPid(awaitPid(socket))
                thread.interrupt()
                thread
            }
        try {
            worker.join(WAIT_TIMEOUT_MILLIS)
            assertFalse(worker.isAlive)
            assertFalse(checkNotNull(owned).isAlive)
            assertInstanceOf(InterruptedException::class.java, failure.get())
        } finally {
            forceTerminate(owned)
            worker.interrupt()
        }
    }

    @Test
    fun `exhausted cleanup reports its own type and retains the original interruption`() {
        val original = InterruptedException("original interruption")
        var fakeNanos = 0L
        val process = UnstoppableProcess { timeout, unit ->
            fakeNanos += unit.toNanos(timeout)
            false
        }
        try {
            Thread.currentThread().interrupt()
            val thrown =
                assertThrows<BazelClientCleanupException> {
                    LiveBazelProcessRunner.terminateClient(
                        process = process,
                        cause = original,
                        clockNanos = { fakeNanos },
                    )
                }
            assertSame(original, thrown.cause)
            assertEquals(1, process.gracefulAttempts)
            assertEquals(1, process.forcedAttempts)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `interrupted query cannot succeed or launch fallback discovery`() {
        listOf(0, 1).forEach { exitCode ->
            val calls = AtomicInteger()
            try {
                assertThrows<InterruptedException> {
                    BazelTopology.queryWithFallback(
                        "//invented:target",
                        workspace,
                        runner = { _, _ ->
                            calls.incrementAndGet()
                            Thread.currentThread().interrupt()
                            BazelQueryOutcome(exitCode, listOf("//invented:Source.kt"))
                        },
                        onStderr = {},
                    )
                }
                assertEquals(1, calls.get())
            } finally {
                Thread.interrupted()
            }
        }
    }

    private fun command(mode: String, pidFile: Path, port: Int? = null): List<String> = buildList {
        add(Path.of(System.getProperty("java.home"), "bin", "java").toString())
        add("-cp")
        add(System.getProperty("java.class.path"))
        add(BazelProcessFixture::class.java.name)
        add(mode)
        add(pidFile.toString())
        if (port != null) add(port.toString())
    }

    private fun openReadinessSocket(): ServerSocket =
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            soTimeout = READINESS_TIMEOUT_MILLIS
        }

    private fun awaitPid(serverSocket: ServerSocket): Long =
        serverSocket.accept().use { client ->
            client.soTimeout = READINESS_TIMEOUT_MILLIS
            client.getInputStream().bufferedReader().readLine().trim().toLong()
        }

    private fun handleForPid(pid: Long): ProcessHandle =
        ProcessHandle.of(pid).orElseThrow {
            AssertionError("Expected live process handle for pid $pid")
        }

    private fun forceTerminate(handle: ProcessHandle?) {
        if (handle != null && handle.isAlive) {
            handle.destroyForcibly()
            handle.onExit().get(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private class UnstoppableProcess(private val onWaitFor: (Long, TimeUnit) -> Boolean) :
        Process() {
        var gracefulAttempts = 0
            private set

        var forcedAttempts = 0
            private set

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = InputStream.nullInputStream()

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int = throw AssertionError("Unbounded waitFor must not be called")

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = onWaitFor(timeout, unit)

        override fun exitValue(): Int = throw IllegalThreadStateException("Still running")

        override fun destroy() {
            gracefulAttempts++
        }

        override fun destroyForcibly(): Process {
            forcedAttempts++
            return this
        }

        override fun isAlive(): Boolean = true
    }

    private companion object {
        const val READINESS_TIMEOUT_MILLIS = 10_000
        const val WAIT_TIMEOUT_SECONDS = 8L
        const val WAIT_TIMEOUT_MILLIS = 8_000L
        const val PID_TIMEOUT_SECONDS = 5L
        const val DEADLINE_TIMEOUT_MILLIS = 200L
        const val SHORT_JOIN_MILLIS = 5_000L
    }
}
