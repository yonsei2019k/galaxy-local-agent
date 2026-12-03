package com.user.localagent

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.user.localagent.core.GoalWaitRecord
import com.user.localagent.core.WaitCondition
import com.user.localagent.scheduling.GoalWaitWork
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DurableGoalRetryValidation {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val context=instrumentation.targetContext
    private fun fixtureId():String {
        val id=InstrumentationRegistry.getArguments().getString("retryFixture").orEmpty()
        assumeTrue("Supply a shared fixture UUID for the two process phases",
            id.matches(Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")))
        return id
    }
    private fun processIdentity()="${Process.myPid()}:${Process.getStartUptimeMillis()}"
    private fun marker(id:String)=File(context.noBackupFilesDir,"goal-retry-$id.fixture")

    @Test fun futureHostRetrySurvivesAReopenedStoreUsesOneUniqueWorkAndCanBeCancelled()=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val host=GoalWaitWork(context)
        val id=UUID.randomUUID().toString()
        val now=System.currentTimeMillis()
        val record=GoalWaitRecord(id,"qa-retry-$id","qa-thread","qa-branch","qa-parent",null,
            WaitCondition.AtTime(now+3_600_000,false),now,now,now+7_200_000,dayKey="qa",
            transientParentDigest="a".repeat(64))
        val key="goal-wait-$id"
        val manager=WorkManager.getInstance(context)
        fun work()=manager.getWorkInfosForUniqueWork(key).get(10,TimeUnit.SECONDS)
        check(host.store.replace(record,null))
        try {
            host.arm(record)
            val reopened=GoalWaitWork(context)
            assertEquals(record,reopened.store.get(record.goalId))
            reopened.arm(record)
            val scheduled=work()
            assertEquals(1,scheduled.size)
            assertEquals(WorkInfo.State.ENQUEUED,scheduled.single().state)
            val refreshed=record.copy(wakesToday=1)
            assertTrue(reopened.store.replace(refreshed,record))
            reopened.cancel(record)
            assertEquals(refreshed,reopened.store.get(record.goalId))
            assertEquals(WorkInfo.State.ENQUEUED,work().single().state)
            reopened.cancel(refreshed)
            assertFalse(reopened.arm(record))
            assertEquals(WorkInfo.State.CANCELLED,work().single().state)
            assertEquals(id,reopened.store.get(record.goalId)?.resumedOnceFor)
        } finally {
            manager.cancelUniqueWork(key).result.get(10,TimeUnit.SECONDS)
            host.store.get(record.goalId)?.let {host.store.remove(it)}
        }
    }

    @Test fun saveRetryBeforeWorkManagerRegistration()=runBlocking {
        val id=fixtureId()
        val host=GoalWaitWork(context)
        val now=System.currentTimeMillis()
        val record=GoalWaitRecord(id=id,goalId="qa-retry-$id",threadId="qa-thread",branchId="qa-branch",
            parentRunId="qa-parent",authorityRevision=null,condition=WaitCondition.AtTime(now+18_000_000,false),
            createdAt=now,startedAt=now,deadlineAt=now+21_600_000,dayKey="qa",transientParentDigest="a".repeat(64))
        check(marker(id).createNewFile())
        check(host.store.replace(record,null))
        marker(id).writeText(processIdentity())
        val work=WorkManager.getInstance(context).getWorkInfosForUniqueWork("goal-wait-$id").get(10,TimeUnit.SECONDS)
        assertTrue(work.isEmpty())
    }

    @Test fun startupRestoresMissingRegistrationAndRejectsStaleArmAfterCancel()=runBlocking {
        val id=fixtureId()
        val host=GoalWaitWork(context)
        val key="goal-wait-$id"
        val manager=WorkManager.getInstance(context)
        fun work()=manager.getWorkInfosForUniqueWork(key).get(5,TimeUnit.SECONDS)
        try {
            assertNotEquals(marker(id).readText(),processIdentity())
            val record=checkNotNull(host.store.get("qa-retry-$id"))
            assertEquals(id,record.id)
            withTimeout(15_000) { while(work().isEmpty())delay(150) }
            val originalJob=work().single()
            assertEquals(WorkInfo.State.ENQUEUED,originalJob.state)
            assertTrue(host.arm(record))
            assertEquals(originalJob.id,work().single().id)
            host.cancel(record)
            assertFalse(GoalWaitWork(context).arm(record))
            val cancelled=work().single()
            assertEquals(originalJob.id,cancelled.id)
            assertEquals(WorkInfo.State.CANCELLED,cancelled.state)
        } finally {
            manager.cancelUniqueWork(key).result.get(10,TimeUnit.SECONDS)
            host.store.get("qa-retry-$id")?.let { host.store.remove(it) }
            assertTrue(marker(id).delete())
        }
    }

    @Test fun discardRetryFixture() {
        val id=fixtureId()
        WorkManager.getInstance(context).cancelUniqueWork("goal-wait-$id").result.get(10,TimeUnit.SECONDS)
        val host=GoalWaitWork(context)
        host.store.get("qa-retry-$id")?.let { check(host.store.remove(it)) }
        if(marker(id).exists())check(marker(id).delete())
    }
}
