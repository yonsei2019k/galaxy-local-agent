package com.user.localagent.diagnostics

import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.user.localagent.briefing.BriefingArchive
import com.user.localagent.core.CredentialRedaction
import com.user.localagent.core.office.OfficeSeat
import com.user.localagent.data.LocalDatabase
import com.user.localagent.officeRoomId
import com.user.localagent.publicChatBody
import com.user.localagent.ui.stripChatArtifactMarkers
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream

/** The paired shell can read only ordinary chat rows visible in the selected room and branch.
 * Never join a run context, tool result, draft, credential store, attachment or learning record.
 */
internal class HeadlessChatHistory(private val database: LocalDatabase) {
    private class ReadError(val code: String) : RuntimeException()

    suspend fun read(path: List<String>): JsonObject = try {
        if (path.size !in 3..7 || path[0] != "v1") invalid()
        when (path[1]) {
            "work" -> HeadlessWorkHistory.read(database, path)
            "rooms", "titles" -> {
                if (path.size !in 3..4) invalid()
                val limit = limit(path[2])
                val after = path.getOrNull(3)?.let(::id)
                database.withTransaction { rooms(limit, after, titles = path[1] == "titles") }
            }
            "branches" -> {
                if (path.size !in 4..5) invalid()
                val thread = id(path[2])
                val limit = limit(path[3])
                val after = path.getOrNull(4)?.let(::id)
                database.withTransaction { branches(thread, limit, after) }
            }
            "messages" -> {
                if (path.size !in 5..6) invalid()
                val thread = id(path[2])
                val branch = id(path[3])
                val limit = limit(path[4])
                val before = path.getOrNull(5)?.let(::id)
                database.withTransaction { messages(thread, branch, limit, before) }
            }
            "body" -> {
                if (path.size != 6) invalid()
                val thread = id(path[2])
                val branch = id(path[3])
                val message = id(path[4])
                val offset = path[5].toIntOrNull()?.takeIf { it >= 0 } ?: invalid()
                val (role, text) = database.withTransaction { readBody(thread, branch, message) }
                val publicText = publicChatBody(text, role != "user", emptyList())
                val displayed = CredentialRedaction.redact(if (role == "user") publicText else stripChatArtifactMarkers(publicText)).text
                if (offset > displayed.length || splitsPair(displayed, offset)) invalid()
                var end = minOf(offset.toLong() + BODY_PAGE, displayed.length.toLong()).toInt()
                if (splitsPair(displayed, end)) end--
                buildJsonObject {
                    put("schemaVersion", 1); put("threadId", thread); put("branchId", branch); put("id", message)
                    put("revision", BriefingArchive.sha(displayed)); put("offset", offset)
                    put("text", displayed.substring(offset, end))
                    put("nextOffset", if (end < displayed.length) JsonPrimitive(end) else JsonNull)
                }
            }
            else -> invalid()
        }
    } catch (e: ReadError) {
        error(e.code)
    }

    private val sql: SupportSQLiteDatabase get() = database.openHelper.readableDatabase

    private fun rooms(limit: Int, after: String?, titles: Boolean): JsonObject {
        val created = after?.let { singleLong("SELECT createdAt FROM chat_threads WHERE id=? AND deletedAt IS NULL", it) }
        val columns = if (titles) ",title" else ""
        val records = sql.query("""
            SELECT id,updatedAt,activeBranchId,archived$columns FROM chat_threads
            WHERE deletedAt IS NULL AND (? IS NULL OR (createdAt,id)<(?,?))
            ORDER BY createdAt DESC,id DESC LIMIT ?
        """.trimIndent(), arrayOf<Any?>(after,created,after,limit+1)).use { cursor ->
            cursor.rows {
                buildJsonObject {
                    put("id", getString(0)); put("updatedAt", getLong(1))
                    put("activeBranchId", getString(2)); put("archived", getInt(3) != 0)
                    if (titles) put("title", CredentialRedaction.redact(getString(4)).text)
                }
            }
        }
        return page("rooms", records, limit)
    }

    private fun branches(thread: String, limit: Int, after: String?): JsonObject {
        singleLong("SELECT createdAt FROM chat_threads WHERE id=? AND deletedAt IS NULL", thread)
        val created = after?.let { singleLong("SELECT createdAt FROM chat_branches WHERE id=? AND threadId=? AND deletedAt IS NULL", it, thread) }
        val records = sql.query("""
            SELECT b.id,b.createdAt,b.id=t.activeBranchId FROM chat_branches b JOIN chat_threads t ON t.id=b.threadId
            WHERE t.id=? AND t.deletedAt IS NULL AND b.deletedAt IS NULL AND (? IS NULL OR (b.createdAt,b.id)>(?,?))
            ORDER BY b.createdAt,b.id LIMIT ?
        """.trimIndent(), arrayOf<Any?>(thread,after,created,after,limit+1)).use { cursor ->
            cursor.rows { buildJsonObject { put("id",getString(0)); put("createdAt",getLong(1)); put("active", getInt(2)!=0) } }
        }
        return page("branches", records, limit, thread)
    }

    private fun messages(thread: String, branch: String, limit: Int, before: String?): JsonObject {
        checkBranch(thread,branch)
        val beforePosition = before?.let {
            singleLong("SELECT ref.position $MEMBERS WHERE t.id=? AND b.id=? AND m.id=? AND $VISIBLE", thread,branch,it,officeRoomId)
        }
        val records = sql.query("""
            SELECT m.id,m.role,m.createdAt,r.id,r.status $MEMBERS
            LEFT JOIN chat_runs r ON r.threadId=t.id AND r.branchId=b.id AND r.id=coalesce(m.runId,(
                SELECT candidate.id FROM chat_runs candidate WHERE candidate.threadId=t.id AND candidate.branchId=b.id
                    AND candidate.userMessageId=m.id ORDER BY candidate.createdAt DESC,candidate.id DESC LIMIT 1
            ))
            WHERE t.id=? AND b.id=? AND $VISIBLE AND (? IS NULL OR ref.position<?)
            ORDER BY ref.position DESC LIMIT ?
        """.trimIndent(),arrayOf<Any?>(thread,branch,officeRoomId,beforePosition,beforePosition,limit+1)).use { cursor ->
            cursor.rows {
                buildJsonObject {
                    put("id",getString(0)); put("role",if (getString(1)=="user") "user" else "assistant"); put("createdAt",getLong(2))
                    if (!isNull(3)) { put("runId",getString(3)); put("status",getString(4)) }
                }
            }
        }
        return page("messages", records, limit, thread, branch)
    }

    private fun readBody(thread: String, branch: String, message: String): Pair<String,String> {
        val role = sql.query("SELECT m.role $MEMBERS WHERE t.id=? AND b.id=? AND m.id=? AND $VISIBLE",
            arrayOf(thread,branch,message,officeRoomId)).use { if(it.moveToFirst()) it.getString(0) else missing() }
        // A streaming reply's chunks can be newer than its checkpoint. Follow ChatStore's segment/sequence order.
        val chunks = sql.query("""
            SELECT c.text FROM chat_segments s JOIN message_chunks c ON c.segmentId=s.id AND c.messageId=s.messageId AND c.runId=s.runId
            WHERE s.messageId=? ORDER BY s.partNumber,s.id,c.sequence
        """.trimIndent(),arrayOf(message)).use { cursor ->
            if (!cursor.moveToFirst()) null else buildString { do { append(cursor.getString(0)) } while(cursor.moveToNext()) }
        }
        if (chunks != null) return role to chunks
        // Never ask CursorWindow to hold an entire large legacy message in one row.
        val bytes = ByteArrayOutputStream()
        do {
            val part = sql.query("SELECT coalesce(substr(CAST(text AS BLOB),?,65536),x'') FROM messages WHERE id=?",
                arrayOf<Any>(bytes.size().toLong()+1,message)).use { cursor -> if (cursor.moveToFirst()) cursor.getBlob(0) else missing() }
            bytes.write(part)
        } while (part.size == 65536)
        return role to bytes.toString(Charsets.UTF_8.name())
    }

    private fun checkBranch(thread:String, branch:String) {
        singleLong("""SELECT b.createdAt FROM chat_branches b JOIN chat_threads t ON t.id=b.threadId
            WHERE t.id=? AND b.id=? AND t.deletedAt IS NULL AND b.deletedAt IS NULL""",thread,branch)
    }

    private fun singleLong(query:String, vararg args:String):Long =
        sql.query(query,args).use { if(it.moveToFirst()) it.getLong(0) else missing() }

    private fun Cursor.rows(row: Cursor.()->JsonObject):List<JsonObject> = buildList {
        while(moveToNext()) add(row())
    }

    private fun page(key:String, records:List<JsonObject>, limit:Int, thread:String?=null, branch:String?=null):JsonObject {
        val selected = records.take(limit)
        return buildJsonObject {
            put("schemaVersion",1)
            thread?.let { put("threadId",it) }; branch?.let { put("branchId",it) }
            put(key, JsonArray(if (key=="messages") selected.asReversed() else selected))
            put("nextCursor", if (records.size>limit) selected.last().getValue("id") else JsonNull)
        }
    }

    companion object {
        private const val BODY_PAGE=4096
        private const val MEMBERS="""FROM chat_threads t JOIN chat_branches b ON b.threadId=t.id AND b.deletedAt IS NULL AND t.deletedAt IS NULL
            JOIN chat_branch_messages ref ON ref.branchId=b.id JOIN messages m ON m.id=ref.messageId AND m.threadId=t.id"""
        // Role names are a fixed product enum; caller input is bound, never interpolated into SQL.
        private val VISIBLE="(m.role IN ('user','assistant') OR (t.id=? AND m.role IN ("+
            OfficeSeat.entries.joinToString(",") { "'office."+it.name+"'" }+")))"
        private val identifier=Regex("[A-Za-z0-9_-]{1,128}")
        private fun id(s:String)=s.takeIf(identifier::matches) ?: invalid()
        private fun limit(s:String)=s.toIntOrNull()?.takeIf { it in 1..60 } ?: invalid()
        private fun invalid():Nothing=throw ReadError("INVALID_REQUEST")
        private fun missing():Nothing=throw ReadError("NOT_FOUND")
        private fun splitsPair(s:String,index:Int)=index in 1 until s.length && s[index-1].isHighSurrogate() && s[index].isLowSurrogate()
        fun error(code:String)=buildJsonObject { put("schemaVersion",1); put("error",code) }
    }
}
