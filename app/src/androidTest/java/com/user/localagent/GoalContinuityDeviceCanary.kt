package com.user.localagent

import android.content.Context
import android.content.ContextWrapper
import android.os.Process
import android.os.SystemClock
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.user.localagent.automation.ChatGoalStore
import com.user.localagent.core.*
import com.user.localagent.data.LocalDatabase
import com.user.localagent.data.LocalRepository
import com.user.localagent.data.ProjectSettings
import com.user.localagent.engine.RustExecutionJournal
import com.user.localagent.workspace.ProjectWorkspace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** Goal records and tool data are isolated in SQLCipher. The foreground Activity supplies normal Android service eligibility. */
@RunWith(AndroidJUnit4::class)
class GoalContinuityDeviceCanary {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val token: String get() {
        val value = InstrumentationRegistry.getArguments().getString("c090Fixture").orEmpty()
        assumeTrue("Supply a new shared c090Fixture UUID for both restart phases",
            value.matches(Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")))
        return value
    }
    private val databaseName get() = "c090-goal-$token.db"
    private val marker get() = File(context.noBackupFilesDir, "c090-goal-$token.marker")
    private val root get() = File(context.noBackupFilesDir, "c090-goal-$token")
    private val prefPrefix get() = "c090-$token-"
    private val fixturePreferences get() = File(root, "used-prefs")
    private val preferenceLock = Any()
    private val openedPreferences = mutableSetOf<String>()
    private fun processIdentity() = "${Process.myPid()}:${Process.getStartUptimeMillis()}"

    private fun fixtureContext() = object : ContextWrapper(context) {
        private fun directory(name: String) = File(root, name).apply { check(isDirectory || mkdirs()) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = directory("files")
        override fun getCacheDir() = directory("cache")
        override fun getNoBackupFilesDir() = directory("no-backup")
        override fun getExternalFilesDir(type: String?) = directory("external")
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            require(name.matches(Regex("[A-Za-z0-9._-]{1,256}")))
            synchronized(preferenceLock) {
                if (openedPreferences.add(name)) {
                    check(root.isDirectory || root.mkdirs())
                    fixturePreferences.appendText("$name\n")
                }
            }
            return baseContext.getSharedPreferences(prefPrefix + name, mode)
        }
    }

    private fun cleanFixture() {
        require(marker.isFile)
        if (context.getDatabasePath(databaseName).exists()) assertTrue(context.deleteDatabase(databaseName))
        if (fixturePreferences.isFile) for (name in fixturePreferences.readLines().distinct()) {
            require(name.matches(Regex("[A-Za-z0-9._-]{1,256}")))
            context.deleteSharedPreferences(prefPrefix + name)
        }
        check(root.canonicalFile.parentFile == context.noBackupFilesDir.canonicalFile)
        if (root.exists()) assertTrue(root.deleteRecursively())
        assertTrue(marker.delete())
    }

    private fun openFixture(): LocalDatabase {
        System.loadLibrary("sqlcipher")
        val fixtureKey = MessageDigest.getInstance("SHA-256").digest("c090-synthetic-$token".toByteArray())
        return Room.databaseBuilder(context, LocalDatabase::class.java, databaseName)
            .openHelperFactory(SupportOpenHelperFactory(fixtureKey))
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE).build()
    }

    @Test fun seedRunningParents() = runBlocking(Dispatchers.IO) {
        check(!context.getDatabasePath(databaseName).exists() && marker.createNewFile()) {
            "Fixture already exists. Use a fresh UUID."
        }
        val db = openFixture()
        try {
            val repo = LocalRepository(db)
            seedParent(repo, "resolved")
            seedParent(repo, "inflight")
        } finally {
            db.close()
        }
        marker.writeText(processIdentity())
    }

    @Test fun seedSettledPublicCheckpoint() = seedPublicCheckpoint(unfinished = false)

    @Test fun seedInterruptedPublicRead() = seedPublicCheckpoint(unfinished = true)

    private fun seedPublicCheckpoint(unfinished: Boolean) = runBlocking(Dispatchers.IO) {
        check(!context.getDatabasePath(databaseName).exists() && marker.createNewFile())
        val db = openFixture()
        try {
            val repo = LocalRepository(db)
            val project = repo.chat.createProject("Synthetic public sources",
                ProjectSettings(useOwnerMemory = false, disabledTools = ToolRegistry.definitions.keys - "read_webpage"))
            val room = repo.chat.createThread(project.id, "Synthetic public sources")
            val access = repo.chat.accessScope(room.id)
            val user = repo.chat.addMessage(room.id, room.activeBranchId, "user", "Verify two synthetic public sources")
            val run = repo.chat.createRun(room.id, room.activeBranchId, user.id, "synthetic-local", runId = "c090-public-partial")
            val goal = ChatGoalStore(repo).saveGuarded(access, GoalDefinition(
                threadId = room.id, projectId = project.id, outcome = user.text,
                criteria = listOf(GoalCriterion(text = "Confirm the second synthetic source")),
                status = GoalStatus.ACTIVE, linkedRunIds = listOf(run.id)))
            val segment = GoalSegmentBinding(goal.id, goal.updatedAt, goalWorkDigest(goal), access.scopeKey,
                access.threadRevision, access.useOwnerMemory, access.memoryEnabled, run.id, null, null, 1,
                System.currentTimeMillis(), 0, 0)
            var request = QueuedChatRequest(run.id, room.id, room.activeBranchId, project.id, user.text, run.modelId,
                false, emptyList(), user.id, goal = goal, goalSegment = segment,
                workspaceBinding = ProjectWorkspace(fixtureContext(), project.workspaceKey).bindingFingerprint())
            repo.chat.updateRunContext(run.id, request.toJson())
            repo.chat.startRun(run.id)
            val clock = GoalActiveClock()
            val binding = goalJournalBinding(request, access.scopeKey).toString()
            val journal = RustExecutionJournal(binding, localGoalJournalProfile(request))
            fun checkpoint(payload: String) = JsonObject(Json.parseToJsonElement(request.toJson()).jsonObject +
                mapOf("sharedEngineState" to Json.parseToJsonElement(payload), "goalActiveMs" to JsonPrimitive(clock.activeMs()))).toString()
            GoalEffectRecorder(journal, { binding }) { payload ->
                repo.chat.checkpointRun(run.id, checkpoint(payload))
            }.use { recorder ->
                for (source in listOf("first", "unavailable")) {
                    val call = ToolRegistry.validate(ToolCall("read-$source", "read_webpage", buildJsonObject {
                        put("url", "https://example.org/$source")
                    }))
                    assertTrue(recorder.begin(call))
                    if (unfinished && source == "unavailable") break
                    val result = if (source == "first") ToolResult(call.id, true, "First synthetic source contents",
                        VerificationState.VERIFIED, "Public body verified")
                    else ToolResult(call.id, false, "Synthetic access failure", VerificationState.FAILED,
                        "HTTP_STATUS_403", effectNotApplied = true)
                    val evidence = StepEvidence(call.name, result.verification, result.verificationSummary,
                        effectNotApplied = result.effectNotApplied)
                    request = request.copy(previousSteps = request.previousSteps + HarnessStep(call, evidence),
                        goalWorkObservations = GoalWorkContext.capture(request.goalWorkObservations, run.id,
                            ObservedToolOutcome(call, result)))
                    recorder.finish(result)
                }
                if (!unfinished) repo.chat.updateRun(run.id, "paused", PARTIAL_SETTLED_CHECKPOINT, checkpoint(recorder.sealCheckpoint()))
            }
        } finally {
            db.close()
        }
        marker.writeText(processIdentity())
    }

    @Test fun verifySettledPublicCheckpointAfterProcessRestart() = runBlocking(Dispatchers.IO) {
        check(marker.isFile && context.getDatabasePath(databaseName).isFile)
        assertNotEquals("Start this phase in a new instrumentation process", marker.readText(), processIdentity())
        val db = openFixture()
        try {
            val repo = LocalRepository(db)
            val parent = checkNotNull(repo.chat.run("c090-public-partial"))
            assertEquals(PARTIAL_SETTLED_CHECKPOINT, parent.errorCode)
            val access = repo.chat.accessScope(parent.threadId)
            val goal = checkNotNull(ChatGoalStore(repo).loadGuarded(access))
            val stored = QueuedChatRequest.fromJson(parent.contextJson)
            assertEquals(JsonPrimitive("First synthetic source contents"),
                GoalWorkContext.forPrompt(stored.goalWorkObservations, 1050).single().jsonObject["excerpt"])
            val unresolved = goalRunEffectsUnresolved(parent, access.scopeKey)
            assertFalse(unresolved)
            val now = System.currentTimeMillis()
            val direct = goalSegmentDecision(parent, goal, access.scopeKey, now, unresolved, useNativeBudget = true)
            assertTrue("Expected continuation, observed $direct", direct is GoalSegmentDecision.Continue)
            val decision = goalRestartDecision(parent, goal, access.scopeKey, now,
                unresolved, useNativeBudget = true) as GoalSegmentDecision.Continue
            assertEquals((direct as GoalSegmentDecision.Continue).binding, decision.binding)
            assertEquals(parent.id, decision.binding.parentRunId)
            assertEquals(2, decision.binding.segmentIndex)
            assertEquals(listOf(VerificationState.VERIFIED, VerificationState.FAILED), decision.ledger.map { it.step.evidence.state })
            assertEquals(JsonPrimitive("HTTP_STATUS_403"),
                goalCheckpointSummary(decision.ledger, readFailuresOnly = true).single().jsonObject["summary"])
        } finally {
            db.close()
            cleanFixture()
        }
    }

    @Test fun verifyInterruptedPublicReadAfterProcessRestart() = runBlocking(Dispatchers.IO) {
        check(marker.isFile && context.getDatabasePath(databaseName).isFile)
        assertNotEquals(marker.readText(), processIdentity())
        val db = openFixture()
        try {
            val repo = LocalRepository(db)
            assertEquals(1, repo.chat.recoverInterruptedRuns())
            val parent = checkNotNull(repo.chat.run("c090-public-partial"))
            assertEquals("process_restarted", parent.errorCode)
            val access = repo.chat.accessScope(parent.threadId)
            val goal = checkNotNull(ChatGoalStore(repo).loadGuarded(access))
            val captured = QueuedChatRequest.fromJson(parent.contextJson)
            assertEquals(JsonPrimitive("First synthetic source contents"),
                GoalWorkContext.forPrompt(captured.goalWorkObservations, 1050).single().jsonObject["excerpt"])
            val unresolved = goalRunEffectsUnresolved(parent, access.scopeKey)
            assertFalse(unresolved)
            val now = System.currentTimeMillis()
            val decision = goalRestartDecision(parent, goal, access.scopeKey, now, unresolved, true)
                as GoalSegmentDecision.Continue
            assertEquals(parent.id, decision.binding.parentRunId)
            assertEquals(1, decision.binding.consumedToolCalls)
            assertEquals(JsonPrimitive("https://example.org/first"), decision.ledger.single().step.arguments["url"])
            assertEquals(VerificationState.VERIFIED, decision.ledger.single().step.evidence.state)
            val child = captured.copy(runId = "restarted-public-child", userMessageId = "restarted-public-user",
                goal = goal.copy(linkedRunIds = listOf(parent.id,"restarted-public-child")),
                goalSegment = decision.binding, goalLedger = decision.ledger, previousSteps = emptyList())
            requireGoalLaunchBinding(child,child.goal,parent,false,now,true)
        } finally {
            db.close()
            cleanFixture()
        }
    }

    private suspend fun seedParent(repo: LocalRepository, kind: String) {
        val project = repo.chat.createProject("Synthetic $kind", ProjectSettings(useOwnerMemory = false,
            disabledTools = ToolRegistry.definitions.keys - if (kind == "resolved") "read_note" else "save_note"))
        val room = repo.chat.createThread(project.id, "Synthetic $kind")
        val access = repo.chat.accessScope(room.id)
        val user = repo.chat.addMessage(room.id, room.activeBranchId, "user", "Read the synthetic fixture note")
        val run = repo.chat.createRun(room.id, room.activeBranchId, user.id, "synthetic-local", runId = "c090-$kind")
        val goal = ChatGoalStore(repo).saveGuarded(access, GoalDefinition(
            threadId = room.id, projectId = project.id, outcome = user.text,
            criteria = listOf(GoalCriterion(text = "Confirm the second synthetic observation")),
            status = GoalStatus.ACTIVE, linkedRunIds = listOf(run.id)))
        val segment = GoalSegmentBinding(goal.id, goal.updatedAt, goalWorkDigest(goal), access.scopeKey,
            access.threadRevision, access.useOwnerMemory, access.memoryEnabled, run.id, null, null, 1,
            System.currentTimeMillis(), 0, 0)
        val scoped = repo.forThread(room.id)
        val note = scoped.saveNote("C090 synthetic note", "Scoped test data")
        var request = QueuedChatRequest(run.id, room.id, room.activeBranchId, project.id, user.text, run.modelId,
            false, emptyList(), user.id, goal = goal, goalSegment = segment,
            workspaceBinding = ProjectWorkspace(fixtureContext(), project.workspaceKey).bindingFingerprint())
        repo.chat.updateRunContext(run.id, request.toJson())
        repo.chat.startRun(run.id)
        val clock = GoalActiveClock()
        val binding = goalJournalBinding(request, access.scopeKey).toString()
        val call = if (kind == "inflight") ToolRegistry.validate(ToolCall("write-fixture", "save_note", buildJsonObject {
            put("title", "C090 unconfirmed write")
            put("content", "The test does not execute this write.")
        })) else ToolRegistry.validate(ToolCall("read-fixture", "read_note", buildJsonObject {
            put("id", note.id)
            put("scope", note.collection)
            put("expectedUpdatedAt", note.updatedAt.toString())
        }))
        val journal = RustExecutionJournal(binding, localGoalJournalProfile(request))
        GoalEffectRecorder(journal, { binding }) { checkpoint ->
            val envelope = Json.parseToJsonElement(request.toJson()).jsonObject
            repo.chat.checkpointRun(run.id, JsonObject(envelope + mapOf(
                "sharedEngineState" to Json.parseToJsonElement(checkpoint),
                "goalActiveMs" to JsonPrimitive(clock.activeMs()))).toString())
        }.use { recorder ->
            assertTrue(recorder.begin(call))
            if (kind == "resolved") {
                val read = checkNotNull(scoped.getNote(note.id))
                assertEquals(note, read)
                val evidence = StepEvidence(call.name, VerificationState.VERIFIED, "Exact synthetic note matched")
                request = request.copy(previousSteps = listOf(HarnessStep(call, evidence)))
                recorder.finish(ToolResult(call.id, true, read.body, evidence.state, evidence.summary))
            }
        }
    }

    @Test fun verifyAfterProcessRestart() = runBlocking(Dispatchers.IO) {
        check(marker.isFile && context.getDatabasePath(databaseName).isFile)
        assertNotEquals("Start this phase in a new instrumentation process", marker.readText(), processIdentity())
        val db = openFixture()
        try {
            val repo = LocalRepository(db)
            val resolvedRow = checkNotNull(repo.chat.run("c090-resolved"))
            val unknownRow = checkNotNull(repo.chat.run("c090-inflight"))
            assertEquals("running", resolvedRow.status)
            assertEquals("running", unknownRow.status)
            val originalGoals = listOf(resolvedRow, unknownRow).associate { row ->
                row.id to checkNotNull(ChatGoalStore(repo).load(row.threadId))
            }
            val selected = ActivityScenario.launch(MainActivity::class.java).use {
                dispatchRecoveredChild(repo)
            }
            for (kind in listOf("resolved", "inflight")) {
                val row = checkNotNull(repo.chat.run("c090-$kind"))
                assertEquals("interrupted", row.status)
                assertEquals(if (kind == "resolved") "process_restarted" else GoalAutopilotPauseReason.UNKNOWN_EFFECT.code, row.errorCode)
                val access = repo.chat.accessScope(row.threadId)
                val goal = originalGoals.getValue(row.id)
                val unknown = goalRunEffectsUnresolved(row, access.scopeKey)
                val now = System.currentTimeMillis()
                val decision = goalRestartDecision(row, goal, access.scopeKey, now, unknown, true)
                if (kind == "inflight") {
                    assertTrue(unknown)
                    assertEquals(GoalSegmentDecision.Pause(GoalAutopilotPauseReason.UNKNOWN_EFFECT), decision)
                    val saved = checkNotNull(ChatGoalStore(repo).loadGuarded(access))
                    assertEquals(GoalStatus.PAUSED, saved.status)
                    assertEquals(listOf(row.id), saved.linkedRunIds)
                    assertEquals(1, repo.chat.runsForThread(row.threadId).size)
                } else {
                    assertFalse(unknown)
                    val next = decision as GoalSegmentDecision.Continue
                    assertEquals(row.id, next.binding.parentRunId)
                    assertEquals(2, next.binding.segmentIndex)
                    assertEquals("read_note", next.ledger.single().step.tool)
                    assertEquals(goalRunActiveMs(row.contextJson, row.startedAt, row.finishedAt), next.binding.activeElapsedMs)
                    assertEquals(next.binding, selected.goalSegment)
                    val child = checkNotNull(repo.chat.run(selected.runId))
                    assertNotNull(child.startedAt)
                    assertEquals("EXECUTION_INITIALIZATION_FAILED", child.errorCode)
                    assertEquals(row.threadId, child.threadId)
                    assertEquals(listOf(row.id, selected.runId), checkNotNull(ChatGoalStore(repo).loadGuarded(access)).linkedRunIds)
                    assertFalse(selected.allowCloudText || selected.allowExternalAgent)
                    requireGoalLaunchBinding(selected, selected.goal, row, false, now, true)
                }
            }
            assertEquals(0, repo.chat.recoverInterruptedRuns())
        } finally {
            db.close()
        }
        cleanFixture()
    }

    /** Let normal startup recover rows, link the new run, commit it and start it. Stop at engine admission. */
    private suspend fun dispatchRecoveredChild(repo: LocalRepository): QueuedChatRequest {
        val isolated = fixtureContext()
        val app = AppContainer(isolated, repositoryOverride = repo, assistantWorkEnabled = false)
        val selected = CompletableDeferred<QueuedChatRequest>()
        val coordinator = withContext(Dispatchers.Main) {
            ChatRunCoordinator(isolated, app, workerEngineFactory = { request ->
                check(request.goalSegment?.parentRunId == "c090-resolved")
                check(com.user.localagent.voice.RunKeepAlive.snapshot(request.runId).active)
                check(selected.complete(request))
                error("Synthetic test stops before choosing any model")
            }, contactLookup = { _, _ -> error("Unexpected contact lookup") },
                externalIntentLauncher = { error("Unexpected external launch") })
        }
        try {
            return withTimeoutOrNull(30_000) {
                val child = selected.await()
                while (repo.chat.run(child.runId)?.errorCode != "EXECUTION_INITIALIZATION_FAILED") delay(25)
                child
            } ?: error(recoveryDiagnostics(repo, isolated, selected.isCompleted))
        } finally {
            coordinator.scope.coroutineContext[Job]?.cancelAndJoin()
            app.cancelIdleUnload()
        }
    }

    private suspend fun recoveryDiagnostics(repo:LocalRepository, isolated:Context, selected:Boolean):String {
        val result=mutableListOf("engineFactoryReached=$selected",
            "foreground="+com.user.localagent.voice.AgentRunService.appOnScreen())
        for(kind in listOf("resolved","inflight")) {
            val parent=repo.chat.run("c090-$kind") ?: continue
            val goal=ChatGoalStore(repo).load(parent.threadId)
            val runs=repo.chat.runsForThread(parent.threadId)
            val states=runs.joinToString(",") { row ->
                val code=row.errorCode?.takeIf {it.matches(Regex("[A-Za-z0-9_]{1,80}"))}.orEmpty()
                val keepAlive=com.user.localagent.voice.RunKeepAlive.snapshot(row.id)
                "${row.status}/$code/${keepAlive.phase}/${keepAlive.reason.orEmpty()}"
            }
            result.add("$kind=${goal?.status}/linked=${goal?.linkedRunIds?.size}/rows=$states")
        }
        val failures=File(isolated.getExternalFilesDir(null),"diagnostics/failures.log")
        if(failures.isFile) {
            val fields=Regex("""(?:stage|code|at)=[A-Za-z0-9_.:-]+""")
            result.add("fixtureLog="+failures.readLines().takeLast(6).joinToString("|") {line->
                fields.findAll(line).joinToString(",") {it.value}
            })
        }
        return "Restart fixture did not reach admitted engine failure: "+result.joinToString(" ")
    }

    /** Explicit cleanup after a failed run is limited to the supplied synthetic fixture UUID. */
    @Test fun discardSyntheticFixture() {
        cleanFixture()
    }

    /** The full run spends 30 real minutes monitoring only a fixed synthetic in-memory condition. */
    @Test fun realActiveClockExcludesApprovalWaitAtNativeLimit() = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("c090Clock")
        assumeTrue("Use c090Clock=full or boundary", mode in setOf("full", "boundary"))
        val limit = GoalSegmentBinding.MAX_DURATION_MS
        assertEquals(1_800_000L, limit)
        val baseline = if (mode == "full") 0L else limit - 2_000L
        val segment = GoalSegmentBinding("fixture", 0, "a".repeat(64), "scope", 0, false, false,
            "fixture-run", null, null, 1, System.currentTimeMillis(), 0, 0)
        val clock = GoalActiveClock(baselineMs = baseline)
        val start = SystemClock.elapsedRealtime()
        var waitingMs = 0L
        clock.excluding {
            val before = clock.activeMs()
            val waitStart = SystemClock.elapsedRealtime()
            delay(2_500)
            waitingMs = SystemClock.elapsedRealtime() - waitStart
            assertEquals(before, clock.activeMs())
            assertNull(goalBudgetStop(segment, 0, clock.activeMs(), 0, true))
        }
        var checks = 0
        var previousCheck = SystemClock.elapsedRealtime()
        var maxCheckGapMs = 0L
        while (true) {
            val observed = SystemClock.elapsedRealtime()
            maxCheckGapMs = maxOf(maxCheckGapMs, observed - previousCheck)
            previousCheck = observed
            val activeMs = clock.activeMs()
            val stop = goalBudgetStop(segment, 0, activeMs, 0, true)
            if (stop != null) {
                assertEquals(GoalAutopilotPauseReason.TIME_BUDGET, stop)
                assertEquals(limit, activeMs)
                break
            }
            checks++
            delay(minOf(1_000L, limit - activeMs))
        }
        val wallMs = SystemClock.elapsedRealtime() - start
        assertTrue(waitingMs >= 2_500 && wallMs >= limit - baseline + waitingMs - 20 && checks > 0)
        instrumentation.sendStatus(0, android.os.Bundle().apply {
            putString("c090ClockEvidence", "mode=$mode baselineMs=$baseline activeMs=${clock.activeMs()} approvalWaitMs=$waitingMs wallMs=$wallMs checks=$checks maxCheckGapMs=$maxCheckGapMs")
        })
        if (mode == "full") {
            assertTrue("Synthetic monitor did not keep executing throughout the 30-minute sample",
                checks >= 1_620 && maxCheckGapMs <= 10_000)
        }
    }
}
