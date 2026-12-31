package dev.sebastiano.indexino.engine

import java.util.PriorityQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Deterministic virtual-time [AutoRefreshScheduler] for controller unit tests. */
internal class FakeAutoRefreshScheduler : AutoRefreshScheduler {
    private class ScheduledTask(
        val runAtNanos: Long,
        val sequence: Long,
        val task: Runnable,
        val intervalNanos: Long? = null,
    ) : Comparable<ScheduledTask> {
        override fun compareTo(other: ScheduledTask): Int {
            val timeOrder = runAtNanos.compareTo(other.runAtNanos)
            return if (timeOrder != 0) timeOrder else sequence.compareTo(other.sequence)
        }
    }

    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    private val queue = PriorityQueue<ScheduledTask>()
    private var sequence = 0L
    private var shutDown = false

    @Volatile private var currentNanos = 0L

    @Volatile private var immediateSubmittedCount = 0L

    fun nowNanos(): Long = currentNanos

    fun immediateSubmitted(): Long = immediateSubmittedCount

    override fun execute(task: Runnable) {
        lock.withLock {
            if (shutDown) throw RejectedExecutionException("FakeAutoRefreshScheduler is shut down")
            immediateSubmittedCount++
            queue.add(ScheduledTask(currentNanos, sequence++, task))
            condition.signalAll()
        }
    }

    override fun schedule(delayNanos: Long, task: Runnable) {
        lock.withLock {
            if (shutDown) throw RejectedExecutionException("FakeAutoRefreshScheduler is shut down")
            val runAt = currentNanos + delayNanos.coerceAtLeast(0L)
            queue.add(ScheduledTask(runAt, sequence++, task))
            condition.signalAll()
        }
    }

    override fun scheduleWithFixedDelay(delayMillis: Long, task: Runnable) {
        val intervalNanos = TimeUnit.MILLISECONDS.toNanos(delayMillis).coerceAtLeast(1L)
        lock.withLock {
            if (shutDown) throw RejectedExecutionException("FakeAutoRefreshScheduler is shut down")
            queue.add(ScheduledTask(currentNanos + intervalNanos, sequence++, task, intervalNanos))
            condition.signalAll()
        }
    }

    override fun shutdownNow() {
        lock.withLock {
            shutDown = true
            queue.clear()
            condition.signalAll()
        }
    }

    fun advanceByMillis(millis: Long) {
        advanceByNanos(TimeUnit.MILLISECONDS.toNanos(millis))
    }

    fun advanceByNanos(nanos: Long) {
        val targetNanos = lock.withLock { currentNanos + nanos.coerceAtLeast(0L) }
        runUntil(targetNanos, advanceClock = true)
    }

    fun drainDue() {
        val targetNanos = lock.withLock { currentNanos }
        runUntil(targetNanos, advanceClock = false)
    }

    fun awaitAndDrainImmediate(targetCount: Long, timeoutSeconds: Long = 5L) {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        lock.withLock {
            while (immediateSubmittedCount < targetCount && !shutDown) {
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0L) {
                    throw AssertionError(
                        "Timed out waiting for immediate task #$targetCount " +
                            "(saw $immediateSubmittedCount)"
                    )
                }
                condition.awaitNanos(remaining)
            }
        }
        drainDue()
    }

    private fun runUntil(targetNanos: Long, advanceClock: Boolean) {
        while (true) {
            val next =
                lock.withLock {
                    if (shutDown) return
                    val head = queue.peek()
                    if (head != null && head.runAtNanos <= targetNanos) {
                        queue.poll()!!.also {
                            if (it.runAtNanos > currentNanos) currentNanos = it.runAtNanos
                        }
                    } else {
                        if (advanceClock && targetNanos > currentNanos) currentNanos = targetNanos
                        null
                    }
                } ?: return
            next.task.run()
            val interval = next.intervalNanos
            if (interval != null) {
                lock.withLock {
                    if (!shutDown) {
                        queue.add(
                            ScheduledTask(currentNanos + interval, sequence++, next.task, interval)
                        )
                    }
                }
            }
        }
    }
}
