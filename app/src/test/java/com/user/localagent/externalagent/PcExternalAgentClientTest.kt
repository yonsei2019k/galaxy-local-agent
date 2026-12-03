package com.user.localagent.externalagent

import com.user.localagent.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Fixed synthetic wire messages; no transport/API/provider/model/device invocation. */
class PcExternalAgentClientTest {
    private val owner="00000000-0000-4000-8000-000000000011"
    private val session="00000000-0000-4000-8000-000000000012"
    @Test fun timeoutCodesIdentifyBridgeOperationWithoutLeakingSessionId() {
        val root="/v1/agent/sessions"
        assertEquals("PC_BRIDGE_TIMEOUT_POST_REGISTER",PcAgentBridgeTransport.timeoutStage(root,"POST"))
        assertEquals("PC_BRIDGE_TIMEOUT_GET_SESSION_STATUS",PcAgentBridgeTransport.timeoutStage("$root/$session","GET"))
        assertEquals("PC_BRIDGE_TIMEOUT_GET_PROVIDER",PcAgentBridgeTransport.timeoutStage("$root/$session/provider","GET"))
        assertEquals("PC_BRIDGE_TIMEOUT_POST_RESULT",PcAgentBridgeTransport.timeoutStage("$root/$session/result","POST"))
    }
    private val call="00000000-0000-4000-8000-000000000013"
    private val capture=ExternalAgentCapture(owner,"thread","branch","project","workspace",4,"a".repeat(64),
        setOf("get_current_datetime"),allowExternalAgent=true)
    private fun proposal()=ExternalAgentProposal(call,1,"get_current_datetime",buildJsonObject {},
        capture.requestDigest,capture.projectBinding,capture.authorityRevision)
    private inner class Wire(val capture:ExternalAgentCapture=this@PcExternalAgentClientTest.capture):AgentBridgeTransport {
        val capability="synthetic_phone_capability_000000000000000000000"
        val calls=mutableListOf<Triple<String,JsonObject?,String?>>()
        var revision=0L
        var pending:JsonElement=JsonNull
        var lastSequence=0
        var corruptDigest=false
        var extra:Pair<String,JsonElement>?=null
        var lastResult:JsonObject?=null
        var timeoutPath:String?=null
        var beforeExchange:(String,String)->Unit={_,_->}
        var allowRetry:(Boolean)->Boolean={true}
        var prepareRetry:(Boolean)->Boolean={true}
        var lastAck:JsonObject?=null
        var afterClaim:()->Unit={}
        var afterReport:()->Unit={}
        fun snapshot(add:Map<String,JsonElement> = emptyMap()):String=buildJsonObject {
            put("sessionId",session);put("revision",revision);put("state","ACTIVE")
            put("expiresAtEpochMs",100_000);put("lastSequence",lastSequence)
            put("allowExternalAgent",true);put("tools",capture.registration().getValue("phoneTools"))
            put("pendingCall",pending);put("restartPolicy","RAM_ONLY_RESTART_REVOKES")
            add.forEach{(key,value)->put(key,value)};extra?.let{put(it.first,it.second)}
        }.toString()
        fun offer(state:String="QUEUED",claimRevision:Long?=null){
            lastSequence=1;revision++
            claimRevision?.let{revision=maxOf(revision,it)}
            pending=buildJsonObject {
                put("callId",call);put("sequence",1);put("state",state);put("tool","get_current_datetime")
                put("arguments",buildJsonObject {});put("requestDigest",capture.requestDigest)
                put("projectBinding",capture.projectBinding);put("authorityRevision",capture.authorityRevision)
                claimRevision?.let{put("claimRevision",it)}
            }
        }
        override suspend fun exchange(path:String,method:String,body:JsonObject?,phoneCapability:String?):String {
            calls+=Triple(path,body,phoneCapability)
            beforeExchange(path,method)
            if(path==timeoutPath){
                timeoutPath=null
                throw PcAgentBridgeTimeout("SYNTHETIC_TIMEOUT",java.net.SocketTimeoutException())
            }
            if(path=="/v1/agent/sessions"){
                check(method=="POST"&&phoneCapability==null&&body==capture.registration())
                return snapshot(mapOf("phoneCapability" to JsonPrimitive(capability)))
            }
            check(phoneCapability==capability)
            return when{
                path.endsWith("/claim")->{
                    check(body!!.keys==setOf("callId","sequence","revision"))
                    check(body.getValue("revision").jsonPrimitive.long==revision)
                    revision++;pending=JsonObject(pending.jsonObject+mapOf("state" to JsonPrimitive("CLAIMED"),"claimRevision" to JsonPrimitive(revision)))
                    afterClaim()
                    snapshot()
                }
                path.endsWith("/result")->{
                    check(body!!.keys==setOf("callId","sequence","revision","result"))
                    check(body.getValue("revision").jsonPrimitive.long==pending.jsonObject.getValue("claimRevision").jsonPrimitive.long)
                    val actual=body.getValue("result").jsonObject
                    check(actual.keys==setOf("success","content","verification","effectNotApplied"))
                    lastResult=actual
                    val digest=if(corruptDigest)"b".repeat(64)else ExternalAgentContract.sha(ExternalAgentContract.sorted(actual).toString())
                    pending=JsonNull;revision++
                    val ack=buildJsonObject{put("callId",call);put("sequence",1);put("resultDigest",digest)}
                    lastAck=ack
                    afterReport()
                    snapshot(mapOf("resultAck" to ack))
                }
                else->snapshot(lastAck?.let{mapOf("resultAck" to it)}.orEmpty())
            }
        }
        override fun cancelNetwork(){}
        override suspend fun permitsReadRetry(sessionStatus:Boolean)=allowRetry(sessionStatus)
        override suspend fun prepareReadRetry(sessionStatus:Boolean)=prepareRetry(sessionStatus)
    }
    @Test fun launchRejectionsUseOnlyKnownCodesOrHttpStatus() {
        assertEquals("PROVIDER_NOT_STARTED",PcAgentBridgeTransport.rejectionCode(404,
            """{"error":"PROVIDER_NOT_STARTED"}""".toByteArray()))
        assertEquals("PC_BRIDGE_HTTP_400",PcAgentBridgeTransport.rejectionCode(400,
            """{"error":"private detail from server"}""".toByteArray()))
        assertEquals("PC_BRIDGE_HTTP_503",PcAgentBridgeTransport.rejectionCode(503,ByteArray(129)))
    }

    @Test fun retriesAReadTimeoutOnceWithoutReplayingAClaim()=runBlocking {
        val wire=Wire()
        val retries=mutableListOf<Pair<String,Int>>()
        val client=PcExternalAgentClient(capture,wire,onRetry={operation,attempt->retries.add(operation to attempt)})
        client.register(capture)
        val route="/v1/agent/sessions/$session"
        wire.timeoutPath=route
        client.poll()
        assertEquals(2,wire.calls.count{it.first==route})
        wire.offer()
        val snapshot=client.poll()
        wire.timeoutPath="$route/claim"
        try {
            client.claim(checkNotNull(snapshot.pending),snapshot.revision)
            fail("Claim timeout was swallowed")
        }catch(_:PcAgentBridgeTimeout){
            assertEquals(1,wire.calls.count{it.first=="$route/claim"})
        }
        assertEquals(listOf("SYNTHETIC_TIMEOUT" to 2,"PC_BRIDGE_CLAIM_RECEIPT_READ" to 2),retries)
        assertEquals(4,wire.calls.count{it.first==route})
    }

    @Test fun activeCloudCatalogSurvivesTheSnapshotCheck()=runBlocking {
        val tools = ExternalAgentContract.NORMAL_PHONE_TOOLS - GoalToolCatalog.unavailableForRun(false)
        val all=ExternalAgentCapture(owner,"thread","branch","project","workspace",4,"a".repeat(64),tools,allowExternalAgent=true)
        val wire=Wire(all);val client=PcExternalAgentClient(all,wire)
        client.register(all);assertEquals(0,client.poll().lastSequence)
    }

    @Test fun resetDuringMidRunStatusReadContinuesTheOriginalClaimExactlyOnce()=runBlocking {
        val wire=Wire()
        val client=PcExternalAgentClient(capture,wire)
        val route="/v1/agent/sessions/$session"
        val live=ExternalAgentLiveAuthority(owner,"thread","branch","project","workspace",4,true,capture.phoneTools)
        var executions=0
        val receipts=mutableListOf<String>()
        val controller=ExternalAgentController(capture,client,{live},{ tool ->
            executions++
            ToolResult(tool.id,true,"12:00",VerificationState.VERIFIED)
        },{ receipts+=it.result.id })
        controller.start()
        wire.offer()
        var lost=true
        wire.beforeExchange={ path,method ->
            if(path==route && method=="GET" && lost) {
                lost=false
                throw java.net.SocketException("synthetic connection reset")
            }
        }
        assertEquals(ExternalAgentController.Pump.EXECUTED,controller.pumpOnce())
        assertEquals(ExternalAgentController.Pump.IDLE,controller.pumpOnce())
        assertEquals(1,executions)
        assertEquals(listOf(call),receipts)
        assertEquals(1,wire.calls.count { it.first=="/v1/agent/sessions" })
        assertEquals(1,wire.calls.count { it.first=="$route/claim" })
        assertEquals(1,wire.calls.count { it.first=="$route/result" })
        assertTrue(wire.calls.drop(1).all { it.third==wire.capability })
    }

    @Test fun connectionRefusedOrNoRouteAllowsOnlyOneAdditionalStatusRead()=runBlocking {
        for(fault in listOf(java.net.ConnectException(),java.net.NoRouteToHostException())) {
            val wire=Wire()
            val client=PcExternalAgentClient(capture,wire)
            client.register(capture)
            wire.beforeExchange={_,_->throw fault}
            assertSame(fault,runCatching {client.providerStatus()}.exceptionOrNull())
            assertEquals(2,wire.calls.count { it.first.endsWith("/provider") })
        }
    }

    @Test fun httpRejectionTlsAndMalformedResponsesDoNotRetry()=runBlocking {
        for(fault in listOf(PcAgentBridgeRejected("SESSION_NOT_FOUND"),
            javax.net.ssl.SSLHandshakeException("synthetic certificate change"),
            java.io.IOException("synthetic unknown failure"))) {
            val wire=Wire()
            val client=PcExternalAgentClient(capture,wire)
            client.register(capture)
            wire.beforeExchange={_,_->throw fault}
            assertSame(fault,runCatching {client.poll()}.exceptionOrNull())
            assertEquals(2,wire.calls.size)
        }
        val wire=Wire()
        val client=PcExternalAgentClient(capture,wire)
        client.register(capture)
        wire.extra="unrecognized" to JsonPrimitive(true)
        assertTrue(runCatching {client.poll()}.isFailure)
        assertEquals(2,wire.calls.size)
    }

    @Test fun resetDuringClaimOrResultNeverReposts()=runBlocking {
        for(lost in listOf("claim","result")) {
            val wire=Wire()
            var receiptReads=0
            wire.prepareRetry={assertFalse(it);receiptReads++;true}
            val client=PcExternalAgentClient(capture,wire)
            client.register(capture)
            wire.offer()
            val status=client.poll()
            val fault=java.net.SocketException("synthetic dropped response")
            wire.beforeExchange={ path,method -> if(method=="POST" && path.endsWith("/$lost"))throw fault }
            assertSame(fault,runCatching {
                val claim=client.claim(proposal(),status.revision)
                client.report(proposal(),ToolResult(call,true,"12:00",VerificationState.VERIFIED),claim.snapshot.revision)
            }.exceptionOrNull())
            assertEquals(1,wire.calls.count { it.first.endsWith("/$lost") })
            assertEquals(1,receiptReads)
        }
    }

    @Test fun droppedResultReplyIsRecoveredOnlyWithItsExactReceiptAndLiveAuthority()=runBlocking {
        for (mode in listOf("matches","wrong digest","revoked")) {
            val wire=Wire()
            val client=PcExternalAgentClient(capture,wire)
            client.register(capture)
            wire.offer()
            val claim=client.claim(proposal(),client.poll().revision)
            val result=ToolResult(call,true,"confirmed",VerificationState.VERIFIED)
            wire.corruptDigest=mode=="wrong digest"
            wire.afterReport={throw PcAgentBridgeTimeout("SYNTHETIC_RESULT_TIMEOUT",java.net.SocketTimeoutException())}
            wire.allowRetry={assertFalse(it);mode!="revoked"}
            val outcome=runCatching {client.report(proposal(),result,claim.snapshot.revision)}
            if(mode=="matches")assertEquals(call,outcome.getOrThrow().callId)
            else assertEquals(if(mode=="revoked")"BRIDGE_AUTHORITY_CHANGED" else "BRIDGE_RESULT_DIGEST_ACK",outcome.exceptionOrNull()?.message)
            assertEquals(1,wire.calls.count {it.first.endsWith("/result")})
            assertEquals(if(mode=="revoked")1 else 2,wire.calls.count {it.first=="/v1/agent/sessions/$session"})
        }
    }

    @Test fun lostClaimReplyExecutesExactlyOnceOnlyForTheCurrentAssignment()=runBlocking {
        for (mode in listOf("matches","another call","changed revision","revoked")) {
            val wire=Wire()
            val client=PcExternalAgentClient(capture,wire)
            val authority=ExternalAgentLiveAuthority(capture.parentRunId,capture.threadId,capture.branchId,
                capture.projectId,capture.projectBinding,capture.authorityRevision,capture.allowExternalAgent,capture.phoneTools)
            var executions=0
            val controller=ExternalAgentController(capture,client,{authority},{tool->
                executions++;ToolResult(tool.id,true,"observed",VerificationState.VERIFIED)
            },{},{1})
            controller.start()
            wire.offer()
            val fault=java.net.SocketException("synthetic dropped claim reply")
            wire.afterClaim={
                if(mode=="another call")wire.pending=JsonObject(wire.pending.jsonObject+
                    ("callId" to JsonPrimitive("00000000-0000-4000-8000-000000000099")))
                if(mode=="changed revision")wire.revision++
                throw fault
            }
            wire.allowRetry={assertFalse(it);mode!="revoked"}
            val outcome=runCatching {controller.pumpOnce()}
            if(mode=="matches"){
                assertEquals(ExternalAgentController.Pump.EXECUTED,outcome.getOrThrow())
                assertEquals(ExternalAgentController.Pump.IDLE,controller.pumpOnce())
            }else if(mode=="revoked")assertEquals("BRIDGE_AUTHORITY_CHANGED",outcome.exceptionOrNull()?.message)
            else assertSame(fault,outcome.exceptionOrNull())
            assertEquals(if(mode=="matches")1 else 0,executions)
            assertEquals(1,wire.calls.count {it.first.endsWith("/claim")})
            assertEquals(executions,wire.calls.count {it.first.endsWith("/result")})
        }
    }

    @Test fun retryChecksAuthorityAfterTheFaultAndPropagatesCancellation()=runBlocking {
        for(stop in listOf("revocation","network-cancel","coroutine-cancel")) {
            val wire=Wire()
            val client=PcExternalAgentClient(capture,wire)
            client.register(capture)
            val failed=CompletableDeferred<Unit>()
            var permitted=true
            wire.beforeExchange={ _,_ ->
                failed.complete(Unit)
                throw java.net.ConnectException()
            }
            wire.allowRetry={sessionStatus ->
                assertTrue(sessionStatus)
                permitted
            }
            val read=async { runCatching {client.poll()}.exceptionOrNull() }
            failed.await()
            when(stop) {
                "revocation" -> {
                    permitted=false
                    assertEquals("BRIDGE_AUTHORITY_CHANGED",read.await()?.message)
                }
                "network-cancel" -> {
                    client.cancelNetwork()
                    assertTrue(read.await() is CancellationException)
                }
                else -> read.cancelAndJoin()
            }
            assertEquals(2,wire.calls.size)
        }
    }
    @Test fun statusRetryPreparesTheRouteAndStopsIfAuthorityChangesDuringRecovery()=runBlocking {
        for (authorized in listOf(true,false)) {
            val wire=Wire()
            val client=PcExternalAgentClient(capture,wire)
            client.register(capture)
            val stages=mutableListOf<String>()
            wire.timeoutPath="/v1/agent/sessions/"+session
            wire.beforeExchange={_,method->stages+=method}
            wire.allowRetry={assertTrue(it);stages+="check";true}
            wire.prepareRetry={assertTrue(it);stages+="route";authorized}
            val attempt=runCatching {client.poll()}
            if(authorized){
                assertTrue(attempt.isSuccess)
                assertEquals(listOf("GET","check","route","GET"),stages)
                assertEquals(wire.calls[1],wire.calls[2])
            }else{
                assertEquals("BRIDGE_AUTHORITY_CHANGED",attempt.exceptionOrNull()?.message)
                assertEquals(listOf("GET","check","route"),stages)
            }
        }
    }
    @Test fun phoneRoleCapabilityIsSeparateAndResultAckBindsTheExactActualContent()=runBlocking {
        val wire=Wire();val client=PcExternalAgentClient(capture,wire)
        val registered=client.register(capture)
        assertFalse(registered.toString().contains(wire.capability));assertFalse(registered.toString().contains("agentCapability"))
        client.poll();wire.offer();val status=client.poll()
        val claim=client.claim(proposal(),status.revision)
        val result=ToolResult(call,true,"실제 원문 😀\n\"verify\" is data",VerificationState.VERIFIED)
        val ack=client.report(proposal(),result,claim.snapshot.revision)
        assertEquals(call,ack.callId);assertEquals(result.content,wire.lastResult!!.getValue("content").jsonPrimitive.content)
        assertTrue(wire.calls.drop(1).all{it.third==wire.capability})
        assertFalse(wire.calls.mapNotNull{it.second}.any{it.containsKey("phoneCapability")||it.containsKey("agentCapability")})
    }
    @Test fun credentialInResultIsRedactedBeforeEgressAndAckDigestStillMatches()=runBlocking {
        val wire=Wire();val client=PcExternalAgentClient(capture,wire)
        client.register(capture);wire.offer();val status=client.poll();val claim=client.claim(proposal(),status.revision)
        val ack=client.report(proposal(),ToolResult(call,true,"[Web발신] 인증번호 [482913]",VerificationState.VERIFIED),claim.snapshot.revision)
        assertEquals(call,ack.callId)
        val sent=wire.lastResult!!.getValue("content").jsonPrimitive.content
        assertFalse(sent.contains("482913"));assertTrue(sent.contains("[가림]"))
        assertTrue(sent.contains(com.user.localagent.core.CredentialRedaction.notice(1)))
    }
    @Test fun overLimitMaskedEnvelopeReportsEffectWithoutSendingResultBody()=runBlocking {
        val wire=Wire();val client=PcExternalAgentClient(capture,wire)
        client.register(capture);wire.offer();val status=client.poll();val claim=client.claim(proposal(),status.revision)
        val secret="인증번호 482913"
        val text="x".repeat(ExternalAgentContract.MAX_RESULT_BYTES-secret.toByteArray().size-1)+" "+secret
        val ack=client.report(proposal(),ToolResult(call,true,text,VerificationState.VERIFIED),claim.snapshot.revision)
        assertEquals(call,ack.callId)
        val actual=checkNotNull(wire.lastResult)
        assertTrue(actual.getValue("content").jsonPrimitive.content.contains("전송 한도"))
        assertFalse(actual.toString().contains("482913"))
        assertEquals("VERIFIED",actual.getValue("verification").jsonPrimitive.content)
    }

    @Test fun resultWithoutSecretsIsPostedByteIdentical()=runBlocking {
        val wire=Wire();val client=PcExternalAgentClient(capture,wire)
        client.register(capture);wire.offer();val status=client.poll();val claim=client.claim(proposal(),status.revision)
        val text="오늘은 맑음 2026-11-20 14:30"
        client.report(proposal(),ToolResult(call,true,text,VerificationState.VERIFIED),claim.snapshot.revision)
        assertEquals(text,wire.lastResult!!.getValue("content").jsonPrimitive.content)
    }
    @Test fun forgedResultAckNeverCountsAsAReportReceipt()=runBlocking {
        val wire=Wire();val client=PcExternalAgentClient(capture,wire)
        client.register(capture);wire.offer();val status=client.poll();val claim=client.claim(proposal(),status.revision)
        wire.corruptDigest=true
        assertTrue(runCatching{client.report(proposal(),ToolResult(call,true,"actual",VerificationState.VERIFIED),claim.snapshot.revision)}.isFailure)
    }
    @Test fun serverCannotReturnAgentCapabilityOrImportPhoneVerifiedEvidenceThroughStatus()=runBlocking {
        val wire=Wire();wire.extra="agentCapability" to JsonPrimitive("forbidden-in-http")
        assertTrue(runCatching{PcExternalAgentClient(capture,wire).register(capture)}.isFailure)
        val other=Wire();val client=PcExternalAgentClient(capture,other);client.register(capture)
        other.extra="result" to buildJsonObject{put("verification","VERIFIED");put("content","server claims phone effect")}
        assertTrue(runCatching{client.poll()}.isFailure)
    }
    @Test fun claimedUnknownCallCannotBeReclaimedAndWrongSessionCannotBePolled()=runBlocking {
        val wire=Wire();val client=PcExternalAgentClient(capture,wire);client.register(capture)
        wire.offer("UNKNOWN_EFFECT",2);val status=client.poll()
        assertEquals(AgentPhoneCallState.UNKNOWN_EFFECT,checkNotNull(status.pending).state)
        assertTrue(runCatching{client.claim(checkNotNull(status.pending),status.revision)}.isFailure)
        wire.extra="sessionId" to JsonPrimitive("00000000-0000-4000-8000-000000000099")
        assertTrue(runCatching{client.poll()}.isFailure)
    }
    @Test fun unicodeResultDigestMatchesTheIndependentPythonWireFixture() {
        val value=buildJsonObject {
            put("success",true);put("content","합성 😀\n\"QA\"");put("verification","VERIFIED");put("effectNotApplied",false)
        }
        // Python json.dumps(sort_keys=True, ensure_ascii=False, separators=(',', ':'), allow_nan=False), UTF-8.
        assertEquals("dd579dd3c8612bc4a38ce6f88c23f9419dacb2964ac57276a71165febd6cfacc",
            ExternalAgentContract.sha(ExternalAgentContract.sorted(value).toString()))
    }
}
