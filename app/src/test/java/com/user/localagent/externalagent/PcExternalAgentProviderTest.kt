package com.user.localagent.externalagent

import com.user.localagent.JipsooniVoice
import com.user.localagent.core.ConversationPrivacy
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Exact launch/plan wire only; provider reports remain untrusted JSON and never ToolResult. */
class PcExternalAgentProviderTest {
    private val owner="00000000-0000-4000-8000-000000000041"
    private val session="00000000-0000-4000-8000-000000000042"
    private val request="synthetic owner request"
    private fun capture(requirePlan:Boolean=true,maxToolCalls:Int=ExternalAgentContract.LEGACY_TOOL_CALLS)=ExternalAgentCapture(owner,"thread","branch","project","workspace",4,
        ExternalAgentContract.sha(request),setOf("get_current_datetime","save_note","search_notes","read_note"),
        allowExternalAgent=true,pcWorkspaceProfile="phone-only",requirePlan=requirePlan,maxToolCalls=maxToolCalls)
    @Test fun contextNegotiationUsesAnAllowedSessionPathOnly(){
        assertTrue(PcAgentBridgeTransport.acceptsPath("/v1/agent/sessions/$session/context-capabilities"))
        assertTrue(PcAgentBridgeTransport.acceptsPath("/v1/agent/sessions/$session/room-session-capabilities"))
        for(path in listOf("/v1/images/$session","/v1/agent/sessions/$session/../context-capabilities",
            "/v1/agent/context-capabilities","https://example.invalid/v1/agent/sessions/$session/context-capabilities")){
            assertFalse(PcAgentBridgeTransport.acceptsPath(path))
        }
    }
    private inner class Wire(private val c:ExternalAgentCapture):AgentBridgeTransport {
        val capability="synthetic_phone_capability_000000000000000000041"
        var plan:JsonElement=JsonNull;var revision=1L;var malformedReport=false
        var lastSequence=0
        var forgedPhoneResult=false
        var expectedContext:JsonObject?=null
        var supportsContext=true
        /** null: an older worker without the route (404); true/false: advertised support. */
        var personaSupport:Boolean?=null
        var expectedPersona:String?=null
        var expectedProvider = "codex"
        var supportsRoom:Boolean?=null
        var expectedRoom:String?=null
        var busyLaunches=0
        var launchFault:IOException?=null
        var registrationFault:IOException?=null
        var registrationReceiptMissing=false
        val registrations=mutableListOf<Pair<String,String>>()
        var providerMissing=false
        var beforeSupportReply:suspend ()->Unit={}
        var personaTimeout=false
        var retryAuthority:(Boolean)->Boolean={true}
        var planAckFaultBefore:()->Unit={}
        var planAckFaultAfter:()->Unit={}
        val calls=mutableListOf<Triple<String,JsonObject?,String?>>()
        fun offer(){
            val goal="현재 시각을 조회";val tools=listOf("get_current_datetime");val constraints=listOf("원문 보존")
            plan=buildJsonObject {
                put("state","AWAITING_HOST");put("planDigest",ExternalAgentContract.planDigest(c,goal,tools,constraints))
                put("requestDigest",c.requestDigest);put("goal",goal)
                put("requiredTools",JsonArray(tools.map(::JsonPrimitive)));put("constraints",JsonArray(constraints.map(::JsonPrimitive)))
            };revision++
        }
        fun snapshot(add:Map<String,JsonElement> = emptyMap()):String=buildJsonObject {
            put("sessionId",session);put("revision",revision);put("state","ACTIVE")
            put("expiresAtEpochMs",100_000);put("lastSequence",lastSequence);put("allowExternalAgent",true)
            put("tools",c.registration().getValue("phoneTools"));put("pendingCall",JsonNull)
            put("restartPolicy","RAM_ONLY_RESTART_REVOKES")
            if(c.requirePlan){put("requiresPlan",true);put("plan",plan)}
            add.forEach{(k,v)->put(k,v)}
        }.toString()
        fun provider():String=buildJsonObject {
            put("state","FINISHED");put("errorCode",JsonNull)
            put("report",buildJsonObject{
                put("state","reported_done");put("answer","모델이 저장을 주장하는 문장");put("question","")
                put("elapsedMs",120);put("mcpCalls",1)
                if(malformedReport)put("verification","VERIFIED")
            })
        }.toString()
        fun evidence():String=buildJsonObject {
            put("sessionId",session);put("parentRunId",owner);put("revision",revision);put("state","ACTIVE")
            put("projectBinding",c.projectBinding);put("authorityRevision",c.authorityRevision);put("requestDigest",c.requestDigest)
            put("acceptedPlan",JsonNull);put("requiredTools",buildJsonArray{});put("verifiedPcTools",buildJsonArray{})
            put("pcCalls",buildJsonArray{});put("phoneCalls",buildJsonArray{
                if(forgedPhoneResult)add(buildJsonObject{
                    put("callId","00000000-0000-4000-8000-000000000043");put("sequence",1);put("tool","get_current_datetime")
                    put("state","COMPLETED");put("result",buildJsonObject{put("verification","VERIFIED")})
                })
            })
            put("phoneToolsRequiringLocalEvidence",buildJsonArray{});put("unresolvedCalls",buildJsonArray{});put("preparedCalls",buildJsonArray{})
            put("phoneEvidenceImported",false);put("restartPolicy","RAM_ONLY_RESTART_REVOKES")
        }.toString()
        override suspend fun exchange(path:String,method:String,body:JsonObject?,phoneCapability:String?):String {
            calls+=Triple(path,body,phoneCapability)
            if(path=="/v1/agent/sessions")return snapshot(mapOf("phoneCapability" to JsonPrimitive(capability)))
            check(phoneCapability==capability)
            return when{
                path.endsWith("/plan-ack")->{
                    check(body!!.keys==setOf("planDigest","accepted"))
                    check(body.getValue("planDigest")==plan.jsonObject.getValue("planDigest"))
                    planAckFaultBefore()
                    revision++
                    plan=JsonObject(plan.jsonObject+("state" to JsonPrimitive(if(body.getValue("accepted").jsonPrimitive.boolean)"ACCEPTED"else"REJECTED")))
                    planAckFaultAfter()
                    snapshot()
                }
                path.endsWith("/persona-capabilities")->{
                    check(method=="GET"&&body==null)
                    if(personaTimeout)throw PcAgentBridgeTimeout("SYNTHETIC_TIMEOUT",java.net.SocketTimeoutException())
                    val support=personaSupport?:throw IllegalStateException("SYNTHETIC_HTTP_404")
                    buildJsonObject {put("officePersonaVersions",buildJsonArray{if(support)add(1)});put("maxOfficePersonaChars",6000)}.toString()
                }
                path.endsWith("/context-capabilities")->{beforeSupportReply();buildJsonObject {
                    put("conversationContextVersions",buildJsonArray{if(supportsContext)add(1)})
                    put("maxContextBytes",12000)
                }.toString()}
                path.endsWith("/room-session-capabilities")->{
                    check(method=="GET"&&body==null)
                    val support=supportsRoom?:throw PcAgentBridgeRejected("PC_BRIDGE_HTTP_404")
                    buildJsonObject {put("roomSessionVersions",buildJsonArray{if(support)add(1)})}.toString()
                }
                path.endsWith("/launch")->{check(method=="POST"&&body==buildJsonObject{
                    expectedPersona?.let{put("officePersona",it)};put("ownerRequest",request);expectedContext?.let{put("conversationContext",it)}
                    if (expectedProvider != "codex") put("provider", expectedProvider)
                    expectedRoom?.let{put("roomSessionKey",it)}
                });if(busyLaunches>0){busyLaunches--;throw PcAgentProviderBusy()};launchFault?.let{throw it};provider()}
                path.endsWith("/provider-cancel")->{check(method=="POST"&&body==buildJsonObject{});provider()}
                path.endsWith("/provider")->{check(method=="GET"&&body==null)
                    if(providerMissing)throw PcAgentBridgeRejected("PROVIDER_NOT_STARTED")
                    provider()}
                path.endsWith("/evidence")->{check(method=="GET"&&body==null);evidence()}
                else->snapshot()
            }
        }
        override fun cancelNetwork(){}
        override suspend fun permitsReadRetry(sessionStatus:Boolean)=retryAuthority(sessionStatus)
        override suspend fun exchangeRegistration(method:String,body:JsonObject?,receipt:String):String {
            registrations+=method to receipt
            if(method=="POST")registrationFault?.let{throw it}
            if(method=="GET"&&registrationReceiptMissing)throw PcAgentBridgeRejected("PC_BRIDGE_HTTP_404")
            return exchange("/v1/agent/sessions",method,body)
        }
    }

    @Test fun registrationRecoversExactReceiptWithoutAnotherRegistration()=runBlocking {
        for(mode in listOf("registered","missing","revoked")){
            val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
            val fault=java.net.SocketException("synthetic lost registration response")
            wire.registrationFault=fault
            wire.registrationReceiptMissing=mode=="missing"
            wire.retryAuthority={mode!="revoked"}
            val result=runCatching{client.register(c)}
            when(mode){
                "registered"->{assertTrue(result.isSuccess);client.poll()}
                "missing"->assertSame(fault,result.exceptionOrNull())
                else->assertEquals("BRIDGE_AUTHORITY_CHANGED",result.exceptionOrNull()?.message)
            }
            assertTrue(runCatching{client.register(c)}.isFailure)
            assertEquals(if(mode=="revoked")listOf("POST")else listOf("POST","GET"),wire.registrations.map{it.first})
            assertEquals(1,wire.registrations.map{it.second}.distinct().size)
        }
    }
    @Test fun roomSelectorIsSentOnlyAfterCurrentPhoneRoleNegotiatesSupport()=runBlocking {
        val key="a".repeat(64)
        for(support in listOf(true,false,null)) {
            val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
            wire.supportsRoom=support
            wire.expectedRoom=key.takeIf {support==true}
            client.register(c)
            client.launchProvider(request,roomSessionKey=key)
            assertTrue(wire.calls[1].first.endsWith("/room-session-capabilities"))
            assertEquals(wire.capability,wire.calls[1].third)
            assertTrue(wire.calls.last().first.endsWith("/launch"))
        }
    }
    @Test fun normalPlanUsesPhoneRoleAndOnlyAckAfterTheExactBoundPlanIsReturned()=runBlocking {
        val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        assertEquals("X-ZipHap-Phone-Capability",PcAgentBridgeTransport.PHONE_CAPABILITY_HEADER)
        client.register(c);client.poll();wire.offer()
        val pending=checkNotNull(client.poll().plan)
        val accepted=client.acknowledgePlan(pending.planDigest,true)
        assertEquals(AgentPlanState.ACCEPTED,accepted.plan!!.state)
        assertEquals(0,accepted.lastSequence)
        assertTrue(wire.calls.drop(1).all{it.third==wire.capability})
        assertTrue(wire.calls.mapNotNull{it.second}.none{it.containsKey("phoneCapability")||it.containsKey("agentCapability")})
    }

    @Test fun lostPlanReplyReadsTheSameDecisionWithoutResendingIt()=runBlocking {
        for(mode in listOf("accepted","rejected","not saved","opposite decision","revoked")) {
            val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
            client.register(c);wire.offer()
            val pending=checkNotNull(client.poll().plan)
            val fault=java.net.SocketException("synthetic dropped decision reply")
            if(mode=="not saved")wire.planAckFaultBefore={throw fault}
            else wire.planAckFaultAfter={
                if(mode=="opposite decision")wire.plan=JsonObject(wire.plan.jsonObject+("state" to JsonPrimitive("REJECTED")))
                throw fault
            }
            wire.retryAuthority={assertFalse(it);mode!="revoked"}
            val result=runCatching {client.acknowledgePlan(pending.planDigest,mode!="rejected")}
            when(mode){
                "accepted"->assertEquals(AgentPlanState.ACCEPTED,result.getOrThrow().plan?.state)
                "rejected"->assertEquals(AgentPlanState.REJECTED,result.getOrThrow().plan?.state)
                "revoked"->assertEquals("BRIDGE_AUTHORITY_CHANGED",result.exceptionOrNull()?.message)
                else->assertSame(fault,result.exceptionOrNull())
            }
            assertEquals(1,wire.calls.count {it.first.endsWith("/plan-ack")})
            assertEquals(if(mode=="revoked")1 else 2,wire.calls.count {it.second==null})
        }
    }

    @Test fun callerAcceptsTheCapturedSequenceLimitAndRejectsAnythingAboveIt()=runBlocking {
        for(limit in listOf(ExternalAgentContract.LEGACY_TOOL_CALLS,ExternalAgentContract.MAX_TOOL_CALLS)){
            val c=capture(maxToolCalls=limit)
            val wire=Wire(c)
            val client=PcExternalAgentClient(c,wire)
            client.register(c)
            wire.lastSequence=limit
            assertEquals(limit,client.poll().lastSequence)
            wire.lastSequence=limit+1
            assertTrue(runCatching { client.poll() }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun launchRetriesOnlyExplicitBusyAndRechecksAuthority()=runBlocking {
        val c=capture();val wire=Wire(c)
        val retries=mutableListOf<Pair<String,Int>>()
        val client=PcExternalAgentClient(c,wire,onRetry={operation,attempt->retries.add(operation to attempt)})
        client.register(c)
        wire.busyLaunches=1
        var checks=0
        client.launchProvider(request,beforeLaunch={checks++})
        assertEquals(2,wire.calls.count{it.first.endsWith("/launch")})
        assertTrue(checks>=2)
        assertEquals(listOf("PROVIDER_BUSY" to 2),retries)
    }
    @Test fun lostLaunchReplyReadsTheExistingProviderOnceWithoutRelaunching()=runBlocking {
        for(mode in listOf("started","missing","revoked")) {
            val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
            client.register(c)
            val fault=PcAgentBridgeTimeout("SYNTHETIC_LAUNCH_TIMEOUT",java.net.SocketTimeoutException())
            wire.launchFault=fault
            wire.providerMissing=mode=="missing"
            wire.retryAuthority={assertFalse(it);mode!="revoked"}
            val response=runCatching {client.launchProvider(request)}
            when(mode){
                "started"->assertEquals("FINISHED",response.getOrThrow().getValue("state").jsonPrimitive.content)
                "missing"->assertSame(fault,response.exceptionOrNull())
                else->assertEquals("BRIDGE_AUTHORITY_CHANGED",response.exceptionOrNull()?.message)
            }
            assertEquals("BRIDGE_PROVIDER_ALREADY_DISPATCHED",runCatching {client.launchProvider(request)}.exceptionOrNull()?.message)
            assertEquals(1,wire.calls.count {it.first.endsWith("/launch")})
            assertEquals(if(mode=="revoked")0 else 1,wire.calls.count {it.first.endsWith("/provider")})
        }
    }
    @Test fun launchRequiresExactCapturedOwnerTextAndAReportCannotBecomePhoneExecutionEvidence()=runBlocking {
        val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        client.register(c);client.poll();val count=wire.calls.size
        assertTrue(runCatching{client.launchProvider(request+" changed")}.isFailure)
        assertEquals(count,wire.calls.size)
        val report=client.launchProvider(request)
        assertEquals("reported_done",report.getValue("report").jsonObject.getValue("state").jsonPrimitive.content)
        assertFalse(report.containsKey("verification"));assertEquals(report,client.providerStatus());assertEquals(report,client.cancelProvider())
        wire.malformedReport=true
        assertTrue(runCatching{client.providerStatus()}.isFailure)
    }
    @Test fun ordinaryVoiceFitsAndReachesBothProvidersWithoutChangingTheRequest() = runBlocking {
        val persona = JipsooniVoice.GUIDANCE + JipsooniVoice.TASK_GUIDANCE
        // Leave room for the public-answer policy and task-specific instructions on the release worker.
        assertTrue(persona.length <= 4_800)
        assertFalse(ConversationPrivacy.sensitiveText(JipsooniVoice.GUIDANCE))
        for (provider in listOf("codex", "claude")) {
            val captured = capture()
            val wire = Wire(captured)
            val client = PcExternalAgentClient(captured, wire)
            client.register(captured)
            wire.personaSupport = true
            wire.expectedPersona = persona
            wire.expectedProvider = provider
            client.launchProvider(request, provider = provider, officePersona = persona)
            val launch = requireNotNull(wire.calls.last().second)
            assertEquals(persona, launch.getValue("officePersona").jsonPrimitive.content)
            assertEquals(request, launch.getValue("ownerRequest").jsonPrimitive.content)
        }
    }

    @Test fun officePersonaIsSentOnlyWhenThePcAdvertisesSupport()=runBlocking {
        assertTrue(PcAgentBridgeTransport.acceptsPath("/v1/agent/sessions/$session/persona-capabilities"))
        val persona="[사무실 인격] 합성 인격 문구"
        for(support in listOf(null,false,true)) {
            val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
            client.register(c)
            wire.personaSupport=support
            wire.expectedPersona=persona.takeIf {support==true}
            client.launchProvider(request,officePersona=persona)
            assertEquals(wire.expectedPersona,wire.calls.last().second!!["officePersona"]?.jsonPrimitive?.content)
            assertEquals(request,wire.calls.last().second!!.getValue("ownerRequest").jsonPrimitive.content)
        }
        val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        client.register(c)
        // No persona for an ordinary room: no capability round-trip at all.
        val before=wire.calls.count{it.first.endsWith("/persona-capabilities")}
        client.launchProvider(request)
        assertEquals(before,wire.calls.count{it.first.endsWith("/persona-capabilities")})
        // Malformed persona text is rejected on the phone before any upload.
        val launches=wire.calls.count{it.first.endsWith("/launch")}
        assertTrue(runCatching{client.launchProvider(request,officePersona="bad\u0000text")}.isFailure)
        assertEquals(launches,wire.calls.count{it.first.endsWith("/launch")})
        // A longer optional persona still carries a normal, unchanged request.
        val longWire=Wire(c);val longClient=PcExternalAgentClient(c,longWire)
        longClient.register(c)
        var starts=0
        val result=longClient.launchProvider(request,officePersona="x".repeat(6001),onLaunchRequest={starts++})
        assertNotNull(result["state"])
        assertEquals(1,starts)
        assertEquals(1,longWire.calls.count{it.first.endsWith("/launch")})
        assertFalse(longWire.calls.last().second!!.containsKey("officePersona"))
        assertEquals(request,longWire.calls.last().second!!.getValue("ownerRequest").jsonPrimitive.content)
    }

    @Test fun optionalPersonaDoesNotTurnRevocationOrCancellationIntoProviderLaunch()=runBlocking {
        for(cancel in listOf(false,true)) {
            val c=capture()
            val wire=Wire(c)
            wire.personaTimeout=true
            wire.retryAuthority={sessionStatus ->
                assertFalse(sessionStatus)
                if(cancel)throw kotlinx.coroutines.CancellationException("synthetic cancellation")
                false
            }
            val client=PcExternalAgentClient(c,wire)
            client.register(c)
            val error=runCatching {client.launchProvider(request,officePersona="합성 안내")}.exceptionOrNull()
            if(cancel)assertTrue(error is kotlinx.coroutines.CancellationException)
            else assertEquals("BRIDGE_AUTHORITY_CHANGED",error?.message)
            assertEquals(1,wire.calls.count {it.first.endsWith("/persona-capabilities")})
            assertFalse(wire.calls.any {it.first.endsWith("/launch")})
        }
    }
    @Test fun contextIsNegotiatedWithoutChangingTheCurrentOwnerRequest()=runBlocking {
        val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        client.register(c)
        val history=buildJsonObject{put("version",1);put("recentTurns",buildJsonArray{});put("previousTask",JsonNull)}
        wire.expectedContext=history
        client.launchProvider(request,history)
        assertTrue(wire.calls[1].first.endsWith("/context-capabilities"))
        assertEquals(history,wire.calls.last().second?.get("conversationContext"))
        assertEquals(ExternalAgentContract.sha(request),c.requestDigest)
        wire.supportsContext=false
        val launches=wire.calls.count{it.first.endsWith("/launch")}
        assertTrue(runCatching{client.launchProvider(request,history)}.isFailure)
        assertEquals(launches,wire.calls.count{it.first.endsWith("/launch")})
    }
    @Test fun revocationWhileContextNegotiationWaitsPreventsHistoryUpload()=runBlocking {
        val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        client.register(c)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        wire.beforeSupportReply={entered.complete(Unit);release.await()}
        var permitted=true
        val history=buildJsonObject{put("version",1);put("recentTurns",buildJsonArray{});put("previousTask",JsonNull)}
        val result=async{runCatching{client.launchProvider(request,history,beforeLaunch={check(permitted)})}}
        entered.await();permitted=false;release.complete(Unit)
        assertTrue(result.await().isFailure)
        assertFalse(wire.calls.any{it.first.endsWith("/launch")})
    }
    @Test fun changingPlanGoalOrListOrderCannotReuseItsDigestAndPhoneOnlyCannotAcquirePcTools()=runBlocking {
        val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        client.register(c);wire.offer()
        wire.plan=JsonObject(wire.plan.jsonObject+("goal" to JsonPrimitive("changed goal")))
        assertTrue(runCatching{client.poll()}.isFailure)
        assertTrue(runCatching{ExternalAgentPlan(AgentPlanState.AWAITING_HOST,
            ExternalAgentContract.planDigest(c,"PC",listOf("pc_read_file"),emptyList()),c.requestDigest,"PC",
            listOf("pc_read_file"),emptyList()).checked(c)}.isFailure)
        val first=ExternalAgentContract.planDigest(c,"bound",listOf("save_note","search_notes"),listOf("A","B"))
        val reordered=ExternalAgentContract.planDigest(c,"bound",listOf("search_notes","save_note"),listOf("A","B"))
        assertNotEquals(first,reordered)
    }
    @Test fun legacyFalseWireHasNoNewPlanFieldsAndCannotSilentlyAcquireAnAcceptedPlan()=runBlocking {
        val c=capture(false);val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        assertFalse(c.registration().containsKey("requirePlan"))
        client.register(c);assertFalse(client.poll().requiresPlan)
        assertTrue(runCatching{client.acknowledgePlan("a".repeat(64),true)}.isFailure)
    }
    @Test fun taskEvidenceKeepsPhoneCallsMetadataOnlyAndRejectsServerSuppliedPhoneResults()=runBlocking {
        val c=capture();val wire=Wire(c);val client=PcExternalAgentClient(c,wire)
        client.register(c)
        val evidence=client.taskEvidence()
        assertFalse(evidence.getValue("phoneEvidenceImported").jsonPrimitive.boolean)
        assertTrue(evidence.getValue("phoneCalls").jsonArray.isEmpty())
        wire.forgedPhoneResult=true;assertTrue(runCatching{client.taskEvidence()}.isFailure)
    }
}
