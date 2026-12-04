package com.bbflight.background_downloader

import android.app.Notification
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class NotificationQueueTest {

    private class FakeJobContext(
        override var notificationId: Int,
        override var runInForeground: Boolean
    ) : TaskJobContext {
        override val appContext: Context
            get() = error("appContext not used in queue test")
        override lateinit var task: Task
        override var notificationConfig: NotificationConfig? = null
        override var notificationProgress: Double = 2.0
        override var networkSpeed: Double = -1.0
        override var taskCanResume: Boolean = false
        override var notificationConfigJsonString: String? = null
        override val isTaskStopped: Boolean = false
        override val runId: String? = null
        override val isActive: Boolean = true

        override suspend fun setForegroundNotification(
            notificationId: Int,
            notification: Notification,
            notificationType: Int
        ) {}

        override fun getInputLong(key: String, defaultValue: Long): Long = defaultValue
        override fun getInputString(key: String): String? = null
        override suspend fun updateNotification(
            task: Task,
            status: TaskStatus,
            progress: Double,
            timeRemaining: Long
        ) {}

        override fun updateEstimatedNetworkBytes(downloadBytes: Long, uploadBytes: Long) {}
    }

    @Test
    fun foregroundWorkersSharingGroupNotificationIdAreNotCollapsed() {
        val groupNotificationId = 42
        val job1 = FakeJobContext(notificationId = groupNotificationId, runInForeground = true)
        val job2 = FakeJobContext(notificationId = groupNotificationId, runInForeground = true)
        val enqueueWorker = FakeJobContext(notificationId = groupNotificationId, runInForeground = false)

        val queue = ArrayDeque<NotificationData>().apply {
            add(NotificationData(job1, NotificationType.running, null))
            add(NotificationData(enqueueWorker, NotificationType.running, null))
            add(NotificationData(job2, NotificationType.running, null))
        }

        val first = NotificationService.dequeueNextNotificationLocked(queue)
        val second = NotificationService.dequeueNextNotificationLocked(queue)
        val third = NotificationService.dequeueNextNotificationLocked(queue)
        val fourth = NotificationService.dequeueNextNotificationLocked(queue)

        assertSame(job1, first?.taskWorker)
        assertSame(enqueueWorker, second?.taskWorker)
        assertSame(job2, third?.taskWorker)
        assertNull(fourth)
    }

    @Test
    fun sameWorkerRunningUpdatesStillCollapse() {
        val groupNotificationId = 42
        val job1 = FakeJobContext(notificationId = groupNotificationId, runInForeground = true)
        val job2 = FakeJobContext(notificationId = groupNotificationId, runInForeground = true)

        val firstUpdate = NotificationData(job1, NotificationType.running, null)
        val secondUpdate = NotificationData(job1, NotificationType.running, null)
        val otherJobUpdate = NotificationData(job2, NotificationType.running, null)

        val queue = ArrayDeque<NotificationData>().apply {
            add(firstUpdate)
            add(otherJobUpdate)
            add(secondUpdate)
        }

        val first = NotificationService.dequeueNextNotificationLocked(queue)
        val second = NotificationService.dequeueNextNotificationLocked(queue)

        assertSame(secondUpdate, first)
        assertSame(otherJobUpdate, second)
        assertEquals(0, queue.size)
    }

    @Test
    fun nonForegroundWorkersSharingGroupNotificationIdStillCollapse() {
        val groupNotificationId = 42
        val worker1 = FakeJobContext(notificationId = groupNotificationId, runInForeground = false)
        val worker2 = FakeJobContext(notificationId = groupNotificationId, runInForeground = false)

        val firstUpdate = NotificationData(worker1, NotificationType.running, null)
        val secondUpdate = NotificationData(worker2, NotificationType.running, null)

        val queue = ArrayDeque<NotificationData>().apply {
            add(firstUpdate)
            add(secondUpdate)
        }

        val first = NotificationService.dequeueNextNotificationLocked(queue)
        assertSame(secondUpdate, first)
        assertEquals(0, queue.size)
    }

    @Test
    fun jobWithQueuedNotificationIsUndelivered() {
        val job1 = FakeJobContext(notificationId = 42, runInForeground = true)
        val job2 = FakeJobContext(notificationId = 42, runInForeground = true)
        val queue = ArrayDeque<NotificationData>().apply {
            add(NotificationData(job2, NotificationType.running, null))
            add(NotificationData(job1, NotificationType.complete, null))
        }

        assertTrue(NotificationService.isUndelivered(queue, inFlight = null, taskWorker = job1))
    }

    @Test
    fun jobWhoseNotificationIsBeingShownIsUndelivered() {
        val job1 = FakeJobContext(notificationId = 42, runInForeground = true)

        assertTrue(NotificationService.isUndelivered(ArrayDeque(), inFlight = job1, taskWorker = job1))
    }

    @Test
    fun jobWithOnlyOtherJobsNotificationsPendingIsDelivered() {
        val job1 = FakeJobContext(notificationId = 42, runInForeground = true)
        val job2 = FakeJobContext(notificationId = 42, runInForeground = true)
        val queue = ArrayDeque<NotificationData>().apply {
            add(NotificationData(job2, NotificationType.running, null))
        }

        assertFalse(NotificationService.isUndelivered(queue, inFlight = job2, taskWorker = job1))
    }

    @Test
    fun resultNotificationIdIsDistinctAndNonZero() {
        val inputs = listOf(0, 1, -1, 42, -42, Int.MIN_VALUE, Int.MAX_VALUE)
        for (runningId in inputs) {
            val resultId = NotificationService.resultNotificationId(runningId)
            assertNotEquals("resultId must differ from runningId $runningId", runningId, resultId)
            assertNotEquals("resultId must be non-zero for runningId $runningId", 0, resultId)
        }
    }

    @Test
    fun sameWorkerCompleteSupersedesUnshownRunningNotification() {
        val runningId = 42
        val resultId = NotificationService.resultNotificationId(runningId)
        val job1 = FakeJobContext(notificationId = runningId, runInForeground = true)

        val running = NotificationData(job1, NotificationType.running, null, notificationId = runningId)
        val complete = NotificationData(
            job1,
            NotificationType.complete,
            null,
            notificationId = resultId,
            cancelNotificationId = runningId
        )

        val queue = ArrayDeque<NotificationData>().apply {
            add(running)
            add(complete)
        }

        val first = NotificationService.dequeueNextNotificationLocked(queue)
        assertSame(complete, first)
        assertEquals(0, queue.size)
    }

    @Test
    fun otherForegroundWorkerCompleteDoesNotCollapseRunningNotification() {
        val runningId = 42
        val resultId = NotificationService.resultNotificationId(runningId)
        val job1 = FakeJobContext(notificationId = runningId, runInForeground = true)
        val job2 = FakeJobContext(notificationId = runningId, runInForeground = true)

        val running = NotificationData(job1, NotificationType.running, null, notificationId = runningId)
        val complete = NotificationData(
            job2,
            NotificationType.complete,
            null,
            notificationId = resultId,
            cancelNotificationId = runningId
        )

        val queue = ArrayDeque<NotificationData>().apply {
            add(running)
            add(complete)
        }

        val first = NotificationService.dequeueNextNotificationLocked(queue)
        val second = NotificationService.dequeueNextNotificationLocked(queue)
        assertSame(running, first)
        assertSame(complete, second)
        assertEquals(0, queue.size)
    }

    @Test
    fun nonForegroundCompleteSupersedesOtherNonForegroundRunningNotification() {
        val runningId = 42
        val resultId = NotificationService.resultNotificationId(runningId)
        val worker1 = FakeJobContext(notificationId = runningId, runInForeground = false)
        val worker2 = FakeJobContext(notificationId = runningId, runInForeground = false)

        val running = NotificationData(worker1, NotificationType.running, null, notificationId = runningId)
        val complete = NotificationData(
            worker2,
            NotificationType.complete,
            null,
            notificationId = resultId,
            cancelNotificationId = runningId
        )

        val queue = ArrayDeque<NotificationData>().apply {
            add(running)
            add(complete)
        }

        val first = NotificationService.dequeueNextNotificationLocked(queue)
        assertSame(complete, first)
        assertEquals(0, queue.size)
    }

    @Test
    fun mergingRunningUpdatePreservesCancelNotificationId() {
        val runningId = 42
        val resultId = NotificationService.resultNotificationId(runningId)
        val job1 = FakeJobContext(notificationId = runningId, runInForeground = true)

        val initialRunning = NotificationData(
            job1,
            NotificationType.running,
            null,
            notificationId = runningId,
            cancelNotificationId = resultId
        )
        val progressUpdate = NotificationData(
            job1,
            NotificationType.running,
            null,
            notificationId = runningId,
            cancelNotificationId = null
        )

        val queue = ArrayDeque<NotificationData>().apply {
            add(initialRunning)
            add(progressUpdate)
        }

        val dequeued = NotificationService.dequeueNextNotificationLocked(queue)
        assertEquals(runningId, dequeued?.notificationId)
        assertEquals(resultId, dequeued?.cancelNotificationId)
        assertEquals(NotificationType.running, dequeued?.notificationType)
        assertEquals(0, queue.size)
    }

    @Test
    fun mergingRunningUpdateIntoRemovalPreservesCancelNotificationId() {
        val runningId = 42
        val resultId = NotificationService.resultNotificationId(runningId)
        val worker = FakeJobContext(notificationId = runningId, runInForeground = false)

        val initialRunning = NotificationData(
            worker,
            NotificationType.running,
            null,
            notificationId = runningId,
            cancelNotificationId = resultId
        )
        val removal = NotificationData(
            worker,
            notificationType = null,
            builder = null,
            notificationId = runningId,
            cancelNotificationId = null
        )

        val queue = ArrayDeque<NotificationData>().apply {
            add(initialRunning)
            add(removal)
        }

        val dequeued = NotificationService.dequeueNextNotificationLocked(queue)
        assertNull(dequeued?.notificationType)
        assertNull(dequeued?.builder)
        assertEquals(runningId, dequeued?.notificationId)
        assertEquals(resultId, dequeued?.cancelNotificationId)
        assertEquals(0, queue.size)
    }

    @Test
    fun deduplicatingRemovalsPreservesCancelNotificationId() {
        val runningId = 42
        val resultId = NotificationService.resultNotificationId(runningId)
        val worker = FakeJobContext(notificationId = runningId, runInForeground = false)

        val firstRemoval = NotificationData(
            worker,
            notificationType = null,
            builder = null,
            notificationId = runningId,
            cancelNotificationId = null
        )
        val secondRemoval = NotificationData(
            worker,
            notificationType = null,
            builder = null,
            notificationId = runningId,
            cancelNotificationId = resultId
        )

        val queue = ArrayDeque<NotificationData>().apply {
            add(firstRemoval)
            add(secondRemoval)
        }

        val dequeued = NotificationService.dequeueNextNotificationLocked(queue)
        assertNull(dequeued?.notificationType)
        assertEquals(runningId, dequeued?.notificationId)
        assertEquals(resultId, dequeued?.cancelNotificationId)
        assertEquals(0, queue.size)
    }
}
