package com.user.localagent.diagnostics

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.user.localagent.briefing.BriefingArchive
import com.user.localagent.data.BranchMessageRef
import com.user.localagent.data.ChatThreadRecord
import com.user.localagent.data.LocalDatabase
import com.user.localagent.data.LocalRepository
import com.user.localagent.data.MessageRecord
import com.user.localagent.data.WorkTraceCode
import com.user.localagent.data.WorkTraceDraft
import com.user.localagent.data.WorkTraceKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.SecureRandom
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class HeadlessChatHistoryValidation {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    @Test fun isolatedEncryptedHistory() = runBlocking(Dispatchers.IO) {
        val shellOnly = Uri.parse("content://${context.packageName}.briefing/v1/rooms/1")
        assertThrows(SecurityException::class.java) {
            context.contentResolver.openFileDescriptor(shellOnly,"r")?.use { fail("Non-shell UID received a chat handle") }
        }
        val name = "qa-headless-${UUID.randomUUID()}.db"
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        System.loadLibrary("sqlcipher")
        val db = Room.databaseBuilder(context, LocalDatabase::class.java, name)
            .openHelperFactory(SupportOpenHelperFactory(key.clone())).setJournalMode(RoomDatabase.JournalMode.TRUNCATE).build()
        try {
            val repo = LocalRepository(db)
            val chat = repo.chat
            val room = chat.createThread(title = "private title")
            val other = chat.createThread(title = "other")
            val branch = room.activeBranchId
            val request = chat.addMessage(room.id,branch,"user","fixture request")
            val (runId,answer) = fixtureRun(repo,room,request.id)
            val hidden = MessageRecord(role="system",text="never public",threadId=room.id,branchId=branch)
            db.dao().message(hidden)
            db.chatDao().ref(BranchMessageRef(branch,hidden.id,90))
            val fork = chat.forkBranch(room.id,request.id)
            val reader = repo.developerChatHistory
            suspend fun get(vararg path:String)=reader.read(listOf("v1", *path))
            suspend fun text(branchId:String, id:String, offset:Int)=get("body",room.id,branchId,id,offset.toString())

            assertEquals("INVALID_REQUEST",get("rooms","61")["error"]!!.jsonPrimitive.content)
            val empty = chat.addMessage(other.id,other.activeBranchId,"assistant","")
            val emptyBody = get("body",other.id,other.activeBranchId,empty.id,"0")
            assertEquals("",emptyBody.getValue("text").jsonPrimitive.content)
            assertEquals(JsonNull,emptyBody.getValue("nextOffset"))
            val rooms = get("rooms","1")
            assertFalse(rooms.toString().contains("private title"))
            assertFalse(rooms["rooms"]!!.jsonArray.first().jsonObject.containsKey("title"))
            val next = rooms["nextCursor"]!!.jsonPrimitive.content
            assertEquals(2,(rooms["rooms"]!!.jsonArray + get("rooms","1",next)["rooms"]!!.jsonArray)
                .map { it.jsonObject.getValue("id") }.distinct().size)
            assertTrue(get("titles","2").toString().contains("private title"))
            assertEquals(2,get("branches",room.id,"5")["branches"]!!.jsonArray.size)
            val newest = get("messages",room.id,branch,"1")
            val newestRow = newest["messages"]!!.jsonArray.single().jsonObject
            assertEquals(answer.id,newestRow["id"]!!.jsonPrimitive.content)
            assertEquals("completed",newestRow["status"]!!.jsonPrimitive.content)
            assertFalse(newestRow.containsKey("text"))
            val older = get("messages",room.id,branch,"1",newest["nextCursor"]!!.jsonPrimitive.content)
            assertEquals(request.id,older["messages"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals(JsonNull,older["nextCursor"])
            val head = text(branch,answer.id,0)
            assertEquals(4095,head["nextOffset"]!!.jsonPrimitive.int)
            val tail = text(branch,answer.id,4095)
            assertEquals(JsonNull,tail["nextOffset"])
            val displayed = head["text"]!!.jsonPrimitive.content + tail["text"]!!.jsonPrimitive.content
            assertEquals("가".repeat(4095)+DISPLAYED_TAIL, displayed)
            assertEquals(BriefingArchive.sha(displayed), head["revision"]!!.jsonPrimitive.content)
            assertEquals(head["revision"],tail["revision"])
            assertEquals("INVALID_REQUEST",text(branch,answer.id,4096)["error"]!!.jsonPrimitive.content)
            assertEquals("NOT_FOUND",text(branch,hidden.id,0)["error"]!!.jsonPrimitive.content)
            assertEquals("NOT_FOUND",text(fork.id,answer.id,0)["error"]!!.jsonPrimitive.content)
            assertEquals("NOT_FOUND",get("messages",other.id,branch,"2")["error"]!!.jsonPrimitive.content)
            val lastWork = get("work",room.id,branch,runId,"1")
            assertEquals("completed",lastWork.getValue("status").jsonPrimitive.content)
            assertEquals("RUN_FINISHED",lastWork.getValue("events").jsonArray.single().jsonObject.getValue("code").jsonPrimitive.content)
            val earlierWork = get("work",room.id,branch,runId,"1",lastWork.getValue("nextCursor").jsonPrimitive.content)
            val firstEvent = earlierWork.getValue("events").jsonArray.single().jsonObject
            assertEquals("TOOL_STARTED",firstEvent.getValue("code").jsonPrimitive.content)
            assertEquals(setOf("id","at","kind","code"),firstEvent.keys)
            assertEquals(JsonNull,earlierWork.getValue("nextCursor"))
            assertFalse(earlierWork.toString().contains("fixture-sensitive"))
            assertEquals("NOT_FOUND",get("work",room.id,fork.id,runId,"1")["error"]!!.jsonPrimitive.content)
            chat.deleteThread(room.id)
            assertEquals("NOT_FOUND",text(branch,answer.id,0)["error"]!!.jsonPrimitive.content)
            assertEquals("NOT_FOUND",get("work",room.id,branch,runId,"1")["error"]!!.jsonPrimitive.content)
        } finally { db.close(); key.fill(0); context.deleteDatabase(name) }
    }

    // These two explicitly requested test-only calls bracket the PC CLI test. No production endpoint can create a fixture.
    @Test fun createShellFixture() = runBlocking(Dispatchers.IO) {
        val (record,title) = fixtureRecord()
        val repo = LocalRepository(context)
        val chat = repo.chat
        check(record.createNewFile()) { "Fixture already exists" }
        val room = try { chat.createRemoteTestThread() } catch (e: Exception) {record.delete();throw e}
        try {
            record.writeText(room.id)
            chat.renameThread(room.id,title)
            val user = chat.addMessage(room.id,room.activeBranchId,"user","합성 시험 문의")
            val (runId, answer) = fixtureRun(repo,room,user.id)
            val fork = chat.forkBranch(room.id,user.id)
            chat.selectBranch(room.id,room.activeBranchId)
            instrumentation.sendStatus(2,Bundle().apply {
                putString("fixtureRoom",room.id); putString("fixtureBranch",room.activeBranchId)
                putString("fixtureOtherBranch",fork.id); putString("fixtureMessage",answer.id); putString("fixtureUser",user.id)
                putString("fixtureRun",runId)
            })
        } catch (e: Exception) {
            chat.deleteThread(room.id,true); record.delete(); throw e
        }
    }

    @Test fun removeShellFixture() = runBlocking(Dispatchers.IO) {
        val (record,title) = fixtureRecord()
        if (!record.isFile) return@runBlocking
        val chat = LocalRepository(context).chat
        val id = UUID.fromString(record.readText()).toString()
        val room = chat.thread(id)
        if (room != null) {
            check(room.title == title && chat.isRemoteTestThread(id) && !room.allowOwnerLearning)
            chat.deleteThread(id,true)
        }
        check(chat.thread(id) == null)
        check(record.delete())
    }

    private fun fixtureRecord():Pair<File,String> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chatHistoryFixtureApproved") == "true")
        val nonce = checkNotNull(args.getString("chatHistoryFixtureNonce"))
        require(Regex("[0-9a-f]{32}").matches(nonce))
        return File(context.noBackupFilesDir,"chat-history-qa-$nonce") to "채팅 조회 시험 $nonce"
    }

    private suspend fun fixtureRun(repo:LocalRepository, room:ChatThreadRecord, request:String):Pair<String,MessageRecord> {
        val chat = repo.chat
        val run = chat.createRun(room.id,room.activeBranchId,request,contextJson="""{"test":"fixture-sensitive-context"}""")
        chat.startRun(run.id)
        val binding = repo.workTrace.open(run.id,room.id)
        repo.workTrace.append(binding,WorkTraceDraft("fixture.start",WorkTraceKind.TOOL,WorkTraceCode.TOOL_STARTED,
            "search_notes","fixture-sensitive-call",argsHash="1".repeat(64),scopeHash="2".repeat(64)))
        val answer = chat.beginAssistant(run.id)
        val segment = chat.beginSegment(run.id,answer.id,1)
        chat.appendChunk(run.id,answer.id,segment.id,0,"가".repeat(4095))
        chat.appendChunk(run.id,answer.id,segment.id,1,RAW_TAIL)
        chat.finishSegment(segment.id)
        chat.updateRun(run.id,"completed")
        repo.workTrace.append(binding,WorkTraceDraft("fixture.end",WorkTraceKind.RUN,WorkTraceCode.RUN_FINISHED))
        return run.id to answer
    }

    companion object {
        private const val RAW_TAIL = "😀 잇기 ghp_0123456789abcdef0123456789abcdef01234567"
        private const val DISPLAYED_TAIL = "😀 잇기 [가림]"
    }
}
