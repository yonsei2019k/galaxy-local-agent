package com.user.localagent.core.connections

import com.user.localagent.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ConnectionContractsTest {
    @Test fun secondPageKeepsTheOriginalQueryAndCanLeadToOneVerifiedTaskAfterRestart()=runBlocking {
        val host=Host()
        val runtime=ConnectionRuntime(host)
        val token="next/+&="
        val search=call("search_gmail_messages","query" to "subject:brief")
        host.responses+=ApiResponse(200,"""{"nextPageToken":"$token","messages":[]}""")
        val first=Json.parseToJsonElement(runtime.execute(search).data).jsonObject
        val next=search.copy(arguments=JsonObject(search.arguments+("pageToken" to first.getValue("pageToken"))))
        host.responses+=ApiResponse(200,"""{"messages":[{"id":"mail2"}]}""")
        val messageId=Json.parseToJsonElement(runtime.execute(next).data).jsonObject.getValue("data")
            .jsonObject.getValue("messages").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
        assertEquals(host.sent.first().url+"&pageToken=next%2F%2B%26%3D",host.sent.last().url)
        host.responses+=ApiResponse(200,"""{"id":"mail2","payload":{"mimeType":"text/plain","body":{"data":"YnJpZWY"}}}""")
        val note=Json.parseToJsonElement(runtime.execute(call("read_gmail_message","id" to messageId)).data)
            .jsonObject.getValue("data").jsonObject.getValue("plainText").jsonPrimitive.content
        val task=ConnectionExecutionScope.bind(call("create_google_task","title" to "follow up","notes" to note,"dueDate" to "2027-02-04"),"original-run")
        host.responses+=ApiResponse(200,"""{"id":"task2"}""")
        host.responses+=ApiResponse(503,"")
        assertEquals(VerificationState.UNVERIFIED,runtime.execute(task).state)
        host.responses+=ApiResponse(200,"""{"id":"task2","title":"follow up","notes":"brief","due":"2027-02-04T00:00:00Z"}""")
        assertTrue(ConnectionRuntime(host).execute(task).success)
        assertEquals(listOf("GET","GET","GET","POST","GET","GET"),host.sent.map {it.method})
    }

    @Test fun pageTokensRemainUsableAfterClippingAndAreLimitedToPagedReads()=runBlocking<Unit> {
        val queries=listOf(call("search_drive_files","query" to "brief"),call("list_google_tasks"),
            call("list_google_form_responses","id" to "form1"),call("list_google_calendar_events",
                "start" to "2027-02-01T00:00:00Z","end" to "2027-02-04T00:00:00Z","calendarId" to "work"))
        val host=Host()
        for(query in queries){
            host.responses+=ApiResponse(200,buildJsonObject {put("items","x".repeat(14000));put("nextPageToken","p/2")}.toString())
            val result=Json.parseToJsonElement(ConnectionRuntime(host).execute(query).data).jsonObject
            assertEquals(JsonPrimitive(true),result["truncated"])
            val second=query.copy(arguments=JsonObject(query.arguments+("pageToken" to result.getValue("pageToken"))))
            ToolRegistry.validate(second)
            assertEquals(host.sent.last().url+"&pageToken=p%2F2",ConnectionRequests.build(second).first.url)
        }
        assertThrows(IllegalArgumentException::class.java){ConnectionRequests.build(call("complete_google_task","id" to "x","pageToken" to "p"))}
    }

    @Test fun mismatchedTaskOrAccountCannotFinishACrossServiceRequest()=runBlocking {
        val host=Host()
        val task=call("create_google_task","title" to "brief","notes" to "read","dueDate" to "2027-02-04")
        val expected=buildJsonObject {put("id","task2");put("title","brief");put("notes","read");put("due","2027-02-04T00:00:00.000Z")}
        host.responses+=ApiResponse(200,"""{"id":"task2"}""")
        for ((key,value) in listOf("id" to "wrong","notes" to "different","due" to "2027-02-05T00:00:00Z")){
            host.responses+=ApiResponse(200,JsonObject(expected+(key to JsonPrimitive(value))).toString())
            assertEquals(key,VerificationState.UNVERIFIED,ConnectionRuntime(host).execute(task).state)
        }
        host.afterSend={host.identity=host.identity!!.copy(generation=2)}
        host.responses+=ApiResponse(200,expected.toString())
        assertEquals("connection_changed",ConnectionRuntime(host).execute(task).code)
        host.afterSend=null
        host.responses+=ApiResponse(200,expected.toString())
        assertTrue(ConnectionRuntime(host).execute(task).success)
        assertEquals(1,host.sent.count {it.method=="POST"})
    }

    @Test fun slackPagesStayInTheirChannelAndCanContinueWithTheLastMessageTime()=runBlocking {
        val h=Host()
        val runtime=ConnectionRuntime(h)
        suspend fun page(args:ToolCall,body:String):JsonObject {
            h.responses+=ApiResponse(200,body)
            return Json.parseToJsonElement(runtime.execute(args).data).jsonObject
        }
        val first=call("read_slack_channel_history","channel" to "C01234")
        val cursor=page(first,"""{"ok":true,"messages":[],"response_metadata":{"next_cursor":"next/+&"}}""")
        assertEquals(JsonPrimitive(true),cursor["hasMore"])
        val second=first.copy(arguments=JsonObject(first.arguments+("pageToken" to cursor.getValue("pageToken"))))
        val older=page(second,"""{"ok":true,"has_more":true,"messages":[{"ts":"102.1"},{"ts":"101.9"}]}""")
        assertTrue(h.sent.last().url.endsWith("channel=C01234&limit=15&cursor=next%2F%2B%26"))
        val third=first.copy(arguments=JsonObject(first.arguments+("latest" to older.getValue("nextLatest"))))
        val end=page(third,"""{"ok":true,"has_more":false,"messages":[]}""")
        assertTrue(h.sent.last().url.endsWith("channel=C01234&limit=15&latest=101.9"))
        assertEquals(JsonPrimitive(false),end["hasMore"])
        assertNull(end["nextLatest"])
    }
    private fun call(name:String,vararg fields:Pair<String,String>,id:String="operation1")=ToolCall(id,name,buildJsonObject {fields.forEach {(k,v)->put(k,v)}})
    private class Host:ConnectionHost {
        var identity:ConnectionAccess?=ConnectionAccess("owner1",1,true,true)
        val sent=mutableListOf<ApiRequest>();val responses=ArrayDeque<ApiResponse>();val records=mutableMapOf<String,MutationRecord>()
        var allowed=true;var clock=1000L;var afterSend:(()->Unit)?=null
        override suspend fun access(service:ConnectedService)=identity
        override suspend fun send(service:ConnectedService,request:ApiRequest):ApiResponse {sent+=request;afterSend?.invoke();return responses.removeFirst()}
        override fun mutation(key:String)=records[key]
        override fun saveMutation(key:String,record:MutationRecord){records[key]=record}
        override fun reserveRequest(service:ConnectedService)=allowed
        override fun now()=clock
    }
    @Test fun excludedServicesAndExtraSendingPermissionsRemainAbsentWhileMailSendsAreHighRisk() {
        for(service in ConnectedService.entries){assertFalse(service.id in ConnectionCatalog.excludedServices);assertFalse(service.scopes(true).any {it.contains("gmail.send")})}
        assertEquals(setOf("send_gmail_message"),ConnectionCatalog.tools.keys.filter {it.contains("send")}.toSet())
        assertFalse(ConnectionCatalog.tools.keys.any {it.contains("delete")})
        assertTrue(GmailSendContract.names.all {ConnectionCatalog.tools.getValue(it).writes&&ConnectionCatalog.tools.getValue(it).definition.risk==Risk.HIGH})
        assertEquals(35,ConnectionCatalog.tools.size)
    }
    @Test fun connectorDoesNotVerifyOrCacheA200ErrorPage()=runBlocking {
        val h=Host()
        val runtime=ConnectionRuntime(h)
        val search=call("search_gmail_messages","query" to "test")
        h.responses+=ApiResponse(200,"<html>Sign in</html>","text/html","error-etag")
        assertEquals("invalid_service_response",runtime.execute(search).code)
        h.responses+=ApiResponse(200,"""{"error":{"message":"missing scope"}}""")
        assertEquals("service_response_rejected",runtime.execute(search).code)
        h.responses+=ApiResponse(200,"""{"resultSizeEstimate":0}""")
        assertTrue(runtime.execute(search).success)
        assertTrue(h.sent.none {"If-None-Match" in it.extraHeaders})

        h.responses+=ApiResponse(200,"""{"id":"different","payload":{"headers":[]}}""")
        assertEquals("message_readback_mismatch",runtime.execute(call("read_gmail_message","id" to "requested")).code)
        h.responses+=ApiResponse(200,"just a text file","text/plain")
        assertTrue(runtime.execute(call("read_drive_text_file","id" to "file")).success)
    }

    @Test fun workspaceReadsBindTargetsAndExcludeUnrequestedData()=runBlocking {
        assertTrue(ToolRegistry.definitions.keys.containsAll(listOf("list_github_repository_issues","read_slack_channel_history")))
        val github=call("list_github_repository_issues","repository" to "sample/team")
        val slack=call("read_slack_channel_history","channel" to "C01234")
        assertEquals("https://api.github.com/repos/sample/team/issues?state=open&sort=updated&direction=desc&per_page=20",ConnectionRequests.build(github).first.url)
        assertEquals("https://slack.com/api/conversations.history?channel=C01234&limit=15",ConnectionRequests.build(slack).first.url)
        for(repository in listOf("sample/..","sample/team?x","sample/team/other","https://example.org/sample/team")){
            assertThrows(IllegalArgumentException::class.java){ConnectionRequests.build(call(github.name,"repository" to repository))}
        }
        assertThrows(IllegalArgumentException::class.java){ConnectionRequests.build(call(slack.name,"channel" to "C123&limit=200"))}
        val host=Host()
        val runtime=ConnectionRuntime(host)
        host.responses+=ApiResponse(200,"""[{"number":1,"title":"first","body":"private-body"},{"number":2,"pull_request":{}}]""")
        val rows=Json.parseToJsonElement(runtime.execute(github).data).jsonObject.getValue("data").jsonArray
        assertEquals(1,rows.size)
        assertEquals(setOf("number","title"),rows.single().jsonObject.keys)
        host.responses+=ApiResponse(200,"""{"ok":false,"error":"missing_scope"}""")
        assertFalse(runtime.execute(slack).success)
        host.responses+=ApiResponse(200,"""{"ok":true,"messages":[{"ts":"1.1","text":"hi","files":[{}]}],"has_more":true}""")
        val result=Json.parseToJsonElement(runtime.execute(slack).data).jsonObject
        assertTrue(result.getValue("hasMore").jsonPrimitive.boolean)
        assertEquals(setOf("ts","text"),result.getValue("data").jsonArray.single().jsonObject.keys)
    }

    @Test fun newPrivateInboxAndBookmarksStayScopedToTheirAccount()=runBlocking {
        val x=call("list_x_bookmarks","pageToken" to "a&b")
        assertEquals(ConnectedService.X_BOOKMARKS,ConnectionRequests.build(x).service)
        assertTrue(ConnectionRequests.build(x).first.url.endsWith("pagination_token=a%26b"))
        assertEquals("imaps://imap.naver.com:993/INBOX",ConnectionRequests.build(call("list_naver_mail_inbox")).first.url)
        for(uri in listOf("imaps://other.test:993/INBOX","imaps://imap.naver.com:993/Trash","https://imap.naver.com/INBOX")){
            assertThrows(IllegalArgumentException::class.java){ApiRequest(uri)}
        }
        val host=Host()
        host.responses+=ApiResponse(200,"""{"data":[{"id":"4","text":"saved","private":"hidden"}],"meta":{"result_count":1,"next_token":"more"}}""")
        val runtime=ConnectionRuntime(host)
        val read=runtime.execute(x)
        assertTrue(read.success)
        val json=Json.parseToJsonElement(read.data).jsonObject
        assertEquals("more",json.getValue("pageToken").jsonPrimitive.content)
        assertFalse(read.data.contains("hidden"))
        host.responses+=ApiResponse(200,"""{"errors":[],"meta":{"result_count":0}}""")
        assertFalse(runtime.execute(x).success)
        host.identity=null
        assertFalse(runtime.execute(x).success)
        assertEquals(2,host.sent.size)
    }
    @Test fun notionNestedBodyCanBeReadWithoutLosingLongTextOrAccountScope()=runBlocking {
        val host=Host()
        val runtime=ConnectionRuntime(host)
        val id="01234567-89ab-cdef-0123-456789abcdef"
        val value="a".repeat(159)+"😀"+"b".repeat(1900)
        val block=buildJsonObject {
            put("object","block");put("id",id);put("type","paragraph");put("has_children",true)
            put("paragraph",buildJsonObject {put("rich_text",buildJsonArray {add(buildJsonObject {put("plain_text",value)})})})
        }
        host.responses+=ApiResponse(200,buildJsonObject {
            put("object","list");put("results",JsonArray(listOf(block)));put("has_more",true);put("next_cursor","a/b")
        }.toString())
        val root=call("search_notion_pages","blockId" to id.replace("-",""),"cursor" to "a/b")
        fun data(response:ConnectionOutcome)=Json.parseToJsonElement(response.data).jsonObject
        val page=data(runtime.execute(root))
        assertTrue(host.sent.single().url.endsWith("/$id/children?page_size=8&start_cursor=a%2Fb"))
        assertEquals("a/b",page.getValue("cursor").jsonPrimitive.content)
        val preview=page.getValue("data").jsonArray.single().jsonObject
        assertTrue(preview.getValue("hasChildren").jsonPrimitive.boolean)
        var item=preview
        val recovered=StringBuilder(item.getValue("text").jsonPrimitive.content)
        while("nextOffset" in item) {
            val offset=item.getValue("nextOffset").jsonPrimitive.content
            host.responses+=ApiResponse(200,block.toString())
            item=data(runtime.execute(call(root.name,"blockId" to id,"offset" to offset))).getValue("data").jsonObject
            assertTrue(host.sent.last().url.endsWith("/blocks/$id"))
            recovered.append(item.getValue("text").jsonPrimitive.content)
        }
        assertEquals(value,recovered.toString())
        host.afterSend={host.identity=null}
        host.responses+=ApiResponse(200,block.toString())
        val revoked=runtime.execute(call(root.name,"blockId" to id,"offset" to "0"))
        assertFalse(revoked.success)
        assertFalse(revoked.data.contains(value.take(50)))
    }

    @Test fun notionInvalidScopesAndYouTubePaginationKeepOriginalReads()=runBlocking {
        val notion="search_notion_pages"
        for(fields in listOf(emptyArray<Pair<String,String>>(),arrayOf("blockId" to "../abc"),arrayOf("blockId" to "a".repeat(32),"query" to "project"),arrayOf("query" to "project","offset" to "3"))) {
            assertThrows(IllegalArgumentException::class.java){ConnectionRequests.build(call(notion,*fields))}
        }
        assertEquals("POST",ConnectionRequests.build(call(notion,"query" to "project")).first.method)
        val yt="list_youtube_playlists"
        val h=Host()
        val rt=ConnectionRuntime(h)
        assertTrue(ConnectionRequests.build(call(yt)).first.url.contains("mine=true"))
        assertThrows(IllegalArgumentException::class.java){ConnectionRequests.build(call(yt,"playlistId" to "foo&mine=true"))}
        h.responses+=ApiResponse(200,"""{"items":[],"nextPageToken":"more"}""")
        val result=rt.execute(call(yt,"playlistId" to "PL_example","pageToken" to "a/b=c"))
        assertTrue(result.success)
        assertTrue(result.data.contains(""""pageToken":"more""""))
        assertTrue(h.sent.single().url.contains("/playlistItems?"))
        assertTrue(h.sent.single().url.endsWith("pageToken=a%2Fb%3Dc"))
    }

    @Test fun broaderGoogleGrantCoversItsReadScopeButNotOtherServices() {
        assertTrue(ConnectedService.DOCS.coveredBy(listOf("https://www.googleapis.com/auth/documents"),true))
        assertFalse(ConnectedService.GMAIL.coveredBy(listOf("https://www.googleapis.com/auth/documents"),false))
        assertFalse(ConnectedService.DRIVE.coveredBy(listOf("https://www.googleapis.com/auth/drive.file"),false))
    }
    @Test fun hostRunScopeSeparatesReusableModelCallIds() {
        val original=call("create_google_task","title" to "할 일",id="1")
        val first=ConnectionExecutionScope.bind(original,"run-a")
        assertEquals(first,ConnectionExecutionScope.bind(original,"run-a"))
        assertNotEquals(first.id,ConnectionExecutionScope.bind(original,"run-b").id)
        assertEquals("1",original.id)
    }
    @Test fun writesCannotExecuteWithoutHostScope() {
        try{ConnectionExecutionScope.bind(call("create_google_task","title" to "할 일"),null);fail()}catch(_:IllegalArgumentException){}
        assertEquals("operation1",ConnectionExecutionScope.bind(call("list_google_tasks"),null).id)
    }
    @Test fun idsCannotInjectPathsOrAuthorities() {
        for(id in listOf("../a","a/b","a?alt=media","a#fragment","https://evil.test","a\\b","..","a\r\nHeader:x")) {
            try{ConnectionRequests.build(call("read_google_document","id" to id));fail(id)}catch(_:IllegalArgumentException){}
        }
    }
    @Test fun onlyFixedHttpsHostsAndHeadersAreAccepted() {
        for(url in listOf("http://www.googleapis.com/a","https://evil.test/a","https://user@www.googleapis.com/a","https://www.googleapis.com:444/a"))try{ApiRequest(url);fail(url)}catch(_:IllegalArgumentException){}
        try{ApiRequest("https://www.googleapis.com/a",extraHeaders=mapOf("Authorization" to "secret"));fail()}catch(_:IllegalArgumentException){}
    }
    @Test fun publicQueryAndDriveOperatorsAreEscaped() {
        val request=ConnectionRequests.build(call("search_drive_files","query" to "a' or trashed=true or name='한글")).first
        assertFalse(request.url.contains(" "));assertFalse(request.url.contains("한글"));assertTrue(request.url.contains("%5C%27"))
    }
    @Test fun sheetsUseRawValuesAndBoundDimensions() {
        val plan=ConnectionRequests.build(call("create_google_sheet","title" to "표","rowsJson" to "[[\"=IMPORTXML(x)\",\"한글\"]]"))
        assertTrue(plan.populate!!.invoke("sheet1").url.endsWith("valueInputOption=RAW"))
        for(raw in listOf("{}","[]","[[1]]","[[true]]"))try{ConnectionRequests.build(call("create_google_sheet","title" to "표","rowsJson" to raw));fail(raw)}catch(_:IllegalArgumentException){}
    }
    @Test fun draftHeaderInjectionIsRejectedAndDraftEndpointRemainsUnsent() {
        try{ConnectionRequests.build(call("create_gmail_draft","to" to "a@example.com","subject" to "hello\r\nBcc: x@example.com","body" to "text"));fail()}catch(_:IllegalArgumentException){}
        val plan=ConnectionRequests.build(call("create_gmail_draft","to" to "a@example.com","subject" to "제목","body" to "본문"))
        assertTrue(plan.first.url.endsWith("/drafts"));assertFalse(plan.first.url.endsWith("/send"))
    }
    @Test fun calendarUsesExplicitOffsetsAndStableEventId() {
        val call=call("create_google_calendar_event","title" to "회의","start" to "2026-10-31T09:00:00+09:00","end" to "2026-10-31T10:00:00+09:00")
        assertEquals(ConnectionRequests.build(call).knownId,ConnectionRequests.build(call).knownId)
        assertTrue(ConnectionRequests.build(call).knownId!!.matches(Regex("[0-9a-f]{64}")))
        try{ConnectionRequests.build(call.copy(arguments=JsonObject(call.arguments+("end" to JsonPrimitive("2026-10-31T08:00:00+09:00")))));fail()}catch(_:IllegalArgumentException){}
    }
    @Test fun tasksRejectInvalidDueDatesAndFormsRequireStringQuestions() {
        try{ConnectionRequests.build(call("create_google_task","title" to "test","dueDate" to "2026-02-30"));fail()}catch(_:Exception){}
        try{ConnectionRequests.build(call("create_google_form","title" to "form","questionsJson" to "[{}]"));fail()}catch(_:IllegalArgumentException){}
    }
    @Test fun missingConnectionAndReadOnlyGrantNeverExecuteWrites()=runBlocking {
        val h=Host();h.identity=null;val runtime=ConnectionRuntime(h)
        assertFalse(runtime.execute(call("list_google_tasks")).success)
        h.identity=ConnectionAccess("owner",1,true,false)
        assertFalse(runtime.execute(call("create_google_task","title" to "할 일")).success)
        assertTrue(h.sent.isEmpty())
    }
    @Test fun writesNeedActualReadbackAndDoNotReplayCreates()=runBlocking {
        val h=Host();h.responses.addAll(listOf(ApiResponse(200,"{\"id\":\"task1\"}"),ApiResponse(200,"{\"id\":\"task1\",\"title\":\"할 일\"}"),ApiResponse(200,"{\"id\":\"task1\",\"title\":\"할 일\"}")))
        val r=ConnectionRuntime(h);val c=call("create_google_task","title" to "할 일")
        assertEquals(VerificationState.VERIFIED,r.execute(c).state);assertTrue(r.execute(c).success)
        assertEquals(listOf("POST","GET","GET"),h.sent.map {it.method})
    }
    @Test fun missingIdsAndUnknownWritesAreNeverReissued()=runBlocking {
        val h=Host();h.responses.add(ApiResponse(200,"{}"));val r=ConnectionRuntime(h);val c=call("create_google_task","title" to "할 일")
        assertFalse(r.execute(c).success);assertFalse(r.execute(c).success);assertEquals(1,h.sent.size)
    }
    @Test fun reauthorizationDoesNotEraseAnUncertainWriteIdentity()=runBlocking {
        val h=Host();h.responses.add(ApiResponse(200,"{}"));val r=ConnectionRuntime(h);val c=call("create_google_task","title" to "할 일")
        assertFalse(r.execute(c).success);h.identity=h.identity!!.copy(generation=999)
        assertFalse(r.execute(c).success);assertEquals(1,h.sent.size)
    }
    @Test fun populatedDocumentRequiresItsActualText()=runBlocking {
        val h=Host();h.responses.addAll(listOf(ApiResponse(200,"{\"documentId\":\"doc1\"}"),ApiResponse(200,"{}"),ApiResponse(200,"{\"documentId\":\"doc1\",\"body\":{\"content\":[]}}")))
        val outcome=ConnectionRuntime(h).execute(call("create_google_document","title" to "제목","content" to "본문"))
        assertFalse(outcome.success);assertEquals(VerificationState.UNVERIFIED,outcome.state);assertEquals(listOf("POST","POST","GET"),h.sent.map {it.method})
    }
    @Test fun changedAuthorityStopsMultiRequestWrite()=runBlocking {
        val h=Host();h.responses.add(ApiResponse(200,"{\"documentId\":\"doc1\"}"));h.afterSend={h.identity=h.identity!!.copy(generation=2)}
        assertFalse(ConnectionRuntime(h).execute(call("create_google_document","title" to "제목","content" to "본문")).success)
        assertEquals(1,h.sent.size)
    }
    @Test fun cacheIsRevalidatedAndScopedToCurrentAccount()=runBlocking {
        val h=Host();h.responses.addAll(listOf(ApiResponse(200,"{\"items\":[]}",etag="v1"),ApiResponse(304,""),ApiResponse(200,"{\"items\":[]}")))
        val r=ConnectionRuntime(h);val c=call("list_google_tasks")
        assertTrue(r.execute(c).success);assertTrue(r.execute(c).data.contains("\"cached\":true"));assertEquals("v1",h.sent[1].extraHeaders["If-None-Match"])
        h.identity=h.identity!!.copy(principal="other-owner");r.execute(c);assertFalse("If-None-Match" in h.sent[2].extraHeaders)
    }
    @Test fun unknownVersionsAreNotServedFromAnUnverifiedTtlCache()=runBlocking {
        val h=Host();h.responses.addAll(listOf(ApiResponse(200,"{}"),ApiResponse(200,"{}")));val r=ConnectionRuntime(h)
        r.execute(call("list_google_tasks"));r.execute(call("list_google_tasks"));assertEquals(2,h.sent.size)
    }
    @Test fun quotaErrorsDoNotRetryOrEnablePaidFeatures()=runBlocking {
        val h=Host();h.responses.add(ApiResponse(429,"private error"));val result=ConnectionRuntime(h).execute(call("list_google_tasks"))
        assertFalse(result.success);assertEquals("quota_exhausted_wait_no_paid_upgrade",result.code);assertFalse(result.data.contains("private error"));assertEquals(1,h.sent.size)
    }
    @Test fun transientReadFailureRetriesTheExactPageOnce() = runBlocking {
        val read = call("search_gmail_messages", "query" to "subject:brief", "pageToken" to "next/2")
        val timeout = Host().apply { afterSend = { if (sent.size == 1) throw java.net.SocketTimeoutException() } }
        val gateway = Host().apply { responses += ApiResponse(503, "{}") }
        for (host in listOf(timeout, gateway)) {
            host.responses += ApiResponse(200, """{"messages":[{"id":"mail1"}]}""")
            assertTrue(ConnectionRuntime(host).execute(read).success)
            assertEquals(listOf(ConnectionRequests.build(read).first, ConnectionRequests.build(read).first), host.sent)
        }
        val unavailable = Host().apply { repeat(2) { responses += ApiResponse(504, "{}") } }
        assertFalse(ConnectionRuntime(unavailable).execute(read).success)
        assertEquals(2, unavailable.sent.size)
    }

    @Test fun readRecoveryStopsWhenTheThreadAccountOrServerRequiresWaiting() = runBlocking {
        val read = call("list_google_tasks")
        val switched = Host().apply {
            responses += ApiResponse(502, "{}")
            afterSend = { identity = identity!!.copy(generation = 2) }
        }
        assertFalse(ConnectionRuntime(switched).execute(read).success)
        assertEquals(1, switched.sent.size)

        val revoked = Host().apply { responses += ApiResponse(502, "{}") }
        var checks = 0
        val denied = ConnectionRuntime(revoked).execute(read, { check(++checks == 1) }, null)
        assertFalse(denied.success)
        assertEquals(1, revoked.sent.size)

        val finishedAfterRevocation = Host().apply { responses += ApiResponse(200, """{"items":[{"title":"private note"}]}""") }
        checks = 0
        val withheld = ConnectionRuntime(finishedAfterRevocation).execute(read, { check(++checks == 1) }, null)
        assertFalse(withheld.success)
        assertFalse(withheld.data.contains("private note"))

        val wait = Host().apply { responses += ApiResponse(503, "{}", hasRetryAfter = true) }
        val waiting = ConnectionRuntime(wait).execute(read)
        assertFalse(waiting.success)
        assertEquals("service_requested_delay", waiting.code)
        assertEquals(1, wait.sent.size)
    }
    @Test fun paginationAndLargeResultsRemainExplicitlyPartial()=runBlocking {
        val h=Host();h.responses.add(ApiResponse(200,buildJsonObject {put("nextPageToken","next");put("data","x".repeat(14000))}.toString()))
        val result=ConnectionRuntime(h).execute(call("list_google_tasks"));assertTrue(result.data.contains("\"hasMore\":true"));assertTrue(result.data.contains("\"truncated\":true"));assertTrue(result.data.contains("\"completeDataset\":false"))
    }
    @Test fun gmailTextIsDecodedButAttachmentsAndHtmlAreNotExecuted()=runBlocking {
        val h=Host();val encoded=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("본문".toByteArray())
        h.responses.add(ApiResponse(200,"{\"id\":\"m1\",\"payload\":{\"mimeType\":\"text/plain\",\"body\":{\"data\":\"$encoded\"}}}"))
        val result=ConnectionRuntime(h).execute(call("read_gmail_message","id" to "m1"));assertTrue(result.data.contains("본문"));assertTrue(result.data.contains("\"htmlExecuted\":false"))
    }

    @Test fun gmailHeadlineTransientFailureIsDistinctFromWaitAndAuthorization() = runBlocking {
        val read = call(GmailHeadlineRead.NAME, "query" to "subject:market")
        val transient = Host().apply { repeat(2) { responses += ApiResponse(503, "{}") } }
        assertEquals(GmailHeadlineRead.TRANSIENT_FAILURE, ConnectionRuntime(transient).execute(read).code)
        assertEquals(2, transient.sent.size)

        val offline = Host().apply { afterSend = { throw java.net.UnknownHostException() } }
        assertEquals(GmailHeadlineRead.TRANSIENT_FAILURE, ConnectionRuntime(offline).execute(read).code)

        val headlineUnavailable = Host().apply {
            responses += ApiResponse(200, """{"messages":[{"id":"mail1"}]}""")
            repeat(2) { responses += ApiResponse(504, "{}") }
        }
        assertEquals(GmailHeadlineRead.TRANSIENT_FAILURE, ConnectionRuntime(headlineUnavailable).execute(read).code)

        val waitingResponses = listOf(ApiResponse(429, "{}"), ApiResponse(503, "{}", hasRetryAfter = true), ApiResponse(403, "{}"))
        for (response in waitingResponses) {
            val host = Host().apply { repeat(2) { responses += response } }
            val result = ConnectionRuntime(host).execute(read)
            assertFalse(result.success)
            assertTrue(result.code != GmailHeadlineRead.TRANSIENT_FAILURE)
        }
    }

    @Test fun gmailHeadlinesReadOnlyMatchedHeadersAndKeepPartialEvidence() = runBlocking {
        val query = call(GmailHeadlineRead.NAME, "query" to "subject:market & after:2026/12/03")
        val host = Host().apply {
            responses += ApiResponse(200, """{"messages":[{"id":"mail1"},{"id":"mail2"},{"id":"mail3"}],"nextPageToken":"more"}""")
            responses += ApiResponse(200, """{"id":"mail1","payload":{"headers":[{"name":"Subject","value":"Market brief"},{"name":"From","value":"news@example.test"},{"name":"To","value":"hidden@example.test"}],"body":{"data":"private-body"}}}""")
            responses += ApiResponse(404, "{}")
            responses += ApiResponse(200, """{"id":"different","payload":{"headers":[]}}""")
        }
        val outcome = ConnectionRuntime(host).execute(query)
        assertTrue(outcome.success)
        assertEquals("gmail_headlines_partial", outcome.code)
        val result = Json.parseToJsonElement(outcome.data).jsonObject
        assertEquals(2, result.getValue("notRetrieved").jsonPrimitive.int)
        assertTrue(result.getValue("hasMore").jsonPrimitive.boolean)
        assertFalse(result.getValue("completeDataset").jsonPrimitive.boolean)
        assertEquals("Market brief", result.getValue("data").jsonArray.single().jsonObject.getValue("subject").jsonPrimitive.content)
        assertFalse(outcome.data.contains("private-body"))
        assertFalse(outcome.data.contains("hidden@example.test"))
        assertTrue(GmailHeadlineRead.NAME in ConnectionCatalog.privateReadNames)
        assertTrue(host.sent.all { it.method == "GET" && it.body == null })
        assertEquals("maxResults=5&q=subject:market & after:2026/12/03", java.net.URI(host.sent.first().url).query)
        assertTrue(host.sent.drop(1).all { "format=metadata" in it.url })
    }

    @Test fun gmailHeadlinesDoNotReturnPreviouslyReadDataAfterTheAccountChanges() = runBlocking {
        val host = Host().apply {
            responses += ApiResponse(200, """{"messages":[{"id":"mail1"},{"id":"mail2"}]}""")
            responses += ApiResponse(200, """{"id":"mail1","payload":{"headers":[{"name":"Subject","value":"private-one"}]}}""")
            responses += ApiResponse(200, """{"id":"mail2","payload":{"headers":[]}}""")
            afterSend = { if (sent.size == 3) identity = identity!!.copy(generation = 2) }
        }
        val outcome = ConnectionRuntime(host).execute(call(GmailHeadlineRead.NAME, "query" to "newer_than:1d"))
        assertFalse(outcome.success)
        assertEquals("connection_changed", outcome.code)
        assertFalse(outcome.data.contains("private-one"))
    }

    @Test fun gmailHeadlinesKeepObservedResultsAndStopAtTheProviderLimit() = runBlocking {
        for (limit in listOf(ApiResponse(429, "{}"), ApiResponse(403,
            """{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}"""))) {
            assertGmailHeadlinesKeepObservedResults(limit)
        }
    }

    private suspend fun assertGmailHeadlinesKeepObservedResults(limit: ApiResponse) {
        val host = Host().apply {
            responses += ApiResponse(200, """{"messages":[{"id":"mail1"},{"id":"mail2"},{"id":"mail3"}]}""")
            responses += ApiResponse(200, """{"id":"mail1","payload":{"headers":[{"name":"Subject","value":"First observed"}]}}""")
            responses += limit
        }
        val outcome = ConnectionRuntime(host).execute(call(GmailHeadlineRead.NAME, "query" to "newer_than:1d"))
        val fields = Json.parseToJsonElement(outcome.data).jsonObject
        assertTrue(outcome.success)
        assertEquals("gmail_headlines_partial", outcome.code)
        assertEquals("quota_exhausted_wait_no_paid_upgrade", fields.getValue("deferredReason").jsonPrimitive.content)
        assertEquals(2, fields.getValue("notRetrieved").jsonPrimitive.int)
        assertEquals(3, host.sent.size)
    }

    @Test fun gmailHeadlinesDistinguishSearchQuotaFromMissingAccess() = runBlocking {
        val request = call(GmailHeadlineRead.NAME, "query" to "newer_than:1d")
        val cases = mapOf(
            "dailyLimitExceeded" to "quota_exhausted_wait_no_paid_upgrade",
            "rateLimitExceeded" to "quota_exhausted_wait_no_paid_upgrade",
            "insufficientPermissions" to "authentication_or_scope_required",
        )
        for ((reason, code) in cases) {
            val host = Host().apply {
                responses += ApiResponse(403, """{"error":{"errors":[{"reason":"$reason"}]}}""")
            }
            val outcome = ConnectionRuntime(host).execute(request)
            assertFalse(outcome.success)
            assertEquals(code, outcome.code)
            assertEquals(1, host.sent.size)
        }
    }
    @Test fun repeatedMessagesArePreservedAndWholeHistoryNeverClaimed() {
        val input="채팅 기록\n--------------- 2026년 10월 30일 금요일 ---------------\n[친구] [오전 9:05] 안녕\n[친구] [오전 9:05] 안녕\n두 번째 메시지의 다음 줄"
        val parsed=KakaoExportParser.parse(input);assertEquals(2,parsed.messages.size);assertEquals("2026-10-30",parsed.messages[0].date);assertTrue(parsed.messages[1].text.contains("다음 줄"));assertFalse(parsed.completeHistory)
    }
    @Test fun mobileExportAndBoundsAreHandled() {
        val result=KakaoExportParser.parse("2026년 10월 30일 오전 9:05, 친구 : 안녕\n2026년 10월 30일 오전 9:06, 나 : 답장",1)
        assertEquals(1,result.messages.size);assertTrue(result.truncated)
        try{KakaoExportParser.parse("\u0000");fail()}catch(_:IllegalArgumentException){}
    }
    @Test fun calendarRequestsKeepSecondsForExactMinuteTimestamps(){
        val start="2026-11-25T00:00:00+09:00"
        val end="2026-11-26T00:00:00+09:00"
        val list=ConnectionRequests.build(call("list_google_calendar_events","start" to start,"end" to end))
        val query=java.net.URI(list.first.url).query
        assertTrue(query.contains("timeMin=$start&timeMax=$end"))
        val create=ConnectionRequests.build(call("create_google_calendar_event","title" to "일정","start" to start,"end" to end))
        val body=Json.parseToJsonElement(checkNotNull(create.first.body)).jsonObject
        assertEquals(start,body.getValue("start").jsonObject.getValue("dateTime").jsonPrimitive.content)
        assertEquals(end,body.getValue("end").jsonObject.getValue("dateTime").jsonPrimitive.content)
    }
}
