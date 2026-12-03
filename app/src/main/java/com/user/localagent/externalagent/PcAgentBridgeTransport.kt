package com.user.localagent.externalagent

import android.content.Context
import com.user.localagent.compute.PcComputeSettings
import com.user.localagent.compute.PcConnection
import com.user.localagent.compute.PcTransport
import com.user.localagent.compute.PcUnavailable
import com.user.localagent.compute.samePair
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class PcAgentBridgeTimeout(val stageCode:String,cause:SocketTimeoutException):
    java.io.IOException("PC 연결 응답 시간 초과 ($stageCode)",cause)

internal class PcAgentProviderBusy:PcUnavailable("PC가 다른 요청을 정리하고 있습니다. 잠시 뒤 다시 시도해 주세요.")

internal class PcAgentBridgeRejected(val code:String):PcUnavailable("PC가 요청을 받지 못했습니다.")

/** Injection seam for source-only tests; it conveys raw JSON so duplicate keys stay detectable. */
interface AgentBridgeTransport {
    suspend fun exchange(path:String,method:String,body:JsonObject?=null,phoneCapability:String?=null):String
    suspend fun exchangeRegistration(method:String,body:JsonObject?,receipt:String):String=
        exchange("/v1/agent/sessions",method,body)
    suspend fun permitsReadRetry(sessionStatus:Boolean):Boolean=true
    suspend fun prepareReadRetry(sessionStatus:Boolean):Boolean=true
    fun cancelNetwork()
}

/** The existing pin, pairing token, no-redirect policy and fixed parent compute-owner are reused. */
class PcAgentBridgeTransport(context:Context,private val parentRunId:String,
    private val beforeLaunchUpload:()->Unit={},private val maxToolCalls:Int=ExternalAgentContract.LEGACY_TOOL_CALLS,
    private val readRetryAllowed:suspend (sessionStatus:Boolean)->Boolean={true},
):AgentBridgeTransport {
    companion object {
        const val PHONE_CAPABILITY_HEADER="X-ZipHap-Phone-Capability"
        private val rejectionCodes=setOf("PROVIDER_NOT_STARTED","PROVIDER_NOT_CONFIGURED",
            "PROVIDER_CONTEXT_UNSUPPORTED","PROVIDER_UNKNOWN","PROVIDER_BUSY","PROVIDER_REQUEST_CHANGED",
            "PROVIDER_CONTEXT_CHANGED","PROVIDER_CHANGED","INVALID_OFFICE_PERSONA","INVALID_CONVERSATION_CONTEXT",
            "SESSION_NOT_ACTIVE","SESSION_NOT_FOUND","PHONE_CONTROL_ONLY",
            "ROOM_CODEX_SCOPE","ROOM_CODEX_SCOPE_CHANGED","ROOM_CODEX_UNAVAILABLE")

        internal fun rejectionCode(status:Int,payload:ByteArray?):String {
            val body=payload?.takeIf { it.size<=128 }?.let {
                runCatching {ExternalAgentContract.parseObject(it.toString(Charsets.UTF_8))}.getOrNull()
            }
            val code=(body?.get("error") as? JsonPrimitive)?.takeIf {it.isString}?.content
            return code?.takeIf {it in rejectionCodes&&body?.keys==setOf("error")}
                ?:"PC_BRIDGE_HTTP_"+status
        }

        internal fun acceptsPath(path:String)=path.matches(Regex("/v1/agent/sessions(?:/[a-f0-9-]{36}(?:/(?:claim|result|cancel|close|plan-ack|launch|provider|provider-cancel|evidence|context-capabilities|persona-capabilities|room-session-capabilities))?)?"))
        private fun operation(path:String):String=when {
            path=="/v1/agent/sessions" -> "REGISTER"
            path.substringAfterLast('/').length==36 -> "SESSION_STATUS"
            else -> path.substringAfterLast('/').replace('-','_').uppercase(java.util.Locale.ROOT)
        }
        internal fun timeoutStage(path:String,method:String)="PC_BRIDGE_TIMEOUT_${method}_${operation(path)}"
        internal fun disconnectStage(path:String)="PC_BRIDGE_DISCONNECT_GET_${operation(path)}"
    }
    private val settings=PcComputeSettings.get(context.applicationContext)
    private val transport=PcTransport(context.applicationContext)
    private var captured:PcConnection?=null
    init { ExternalAgentContract.uuid(parentRunId) }
    override suspend fun exchange(path:String,method:String,body:JsonObject?,phoneCapability:String?):String=
        exchangeRequest(path,method,body,phoneCapability)

    override suspend fun exchangeRegistration(method:String,body:JsonObject?,receipt:String):String {
        require(receipt.matches(Regex("[a-f0-9]{64}")))
        return exchangeRequest("/v1/agent/sessions",method,body,null,receipt)
    }

    private suspend fun exchangeRequest(path:String,method:String,body:JsonObject?,phoneCapability:String?,
        registrationReceipt:String?=null):String=withContext(Dispatchers.IO) {
        require(acceptsPath(path))
        require(method in setOf("GET","POST")&&(method!="GET"||body==null))
        phoneCapability?.let { require(it.matches(Regex("[A-Za-z0-9_-]{32,256}"))) }
        currentCoroutineContext().ensureActive()
        val registration=path=="/v1/agent/sessions" && method=="POST"
        val config=captured?:run {
            val route=if(registration)transport.checkRegistrationRoute(parentRunId)
                ?:throw PcAgentBridgeRejected("PC_REGISTRATION_ROUTE_UNCONFIRMED")
                else transport.available(computeOwner=parentRunId)?:throw PcUnavailable()
            route.also { captured=it }
        }
        val live=settings.snapshot()?:throw PcAgentBridgeRejected("BRIDGE_PAIRING_CHANGED")
        check(live.serverId==config.serverId&&live.certificateSha256==config.certificateSha256&&live.token==config.token){"BRIDGE_PAIRING_CHANGED"}
        val bytes=body?.toString()?.toByteArray(Charsets.UTF_8)
        require(bytes==null||bytes.size<=ExternalAgentContract.MAX_WIRE_BYTES)
        // open(body=null) does not connect yet, so role capability is set before any bytes are sent.
        val connection=transport.open(config,path,method,timeout=10_000,computeOwner=parentRunId)
        try {
            connection.setRequestProperty("X-ZipHap-Provider-Progress","1")
            // Older paired workers ignore this header and keep their original limit.
            if(path=="/v1/agent/sessions"&&maxToolCalls!=ExternalAgentContract.LEGACY_TOOL_CALLS)
                connection.setRequestProperty("X-ZipHap-Tool-Budget",maxToolCalls.toString())
            phoneCapability?.let { connection.setRequestProperty(PHONE_CAPABILITY_HEADER,it) }
            registrationReceipt?.let {connection.setRequestProperty("X-ZipHap-Registration-Receipt",it)}
            if(bytes!=null){
                connection.doOutput=true;connection.setRequestProperty("Content-Type","application/json")
                connection.setFixedLengthStreamingMode(bytes.size)
            }
            transport.cancellable(connection) {
                if(bytes!=null)connection.outputStream.use {
                    if(path.endsWith("/launch"))beforeLaunchUpload()
                    it.write(bytes)
                }
                val status=connection.responseCode
                if(status !in 200..299&&(registration||registrationReceipt!=null||path.endsWith("/launch")||path.endsWith("/provider")||path.endsWith("/room-session-capabilities"))){
                    val payload=try {
                        connection.errorStream?.use {stream->
                            val buffer=ByteArray(129)
                            var size=0
                            while(size<buffer.size){
                                val count=stream.read(buffer,size,buffer.size-size)
                                if(count<=0)break
                                size+=count
                            }
                            buffer.copyOf(size)
                        }
                    }catch(_:IOException){null}
                    val code=rejectionCode(status,payload)
                    if(status==409&&path.endsWith("/launch")&&code=="PROVIDER_BUSY")throw PcAgentProviderBusy()
                    throw PcAgentBridgeRejected(code)
                }
                if(status !in 200..299)throw PcUnavailable("외부 에이전트 세션이 만료되었거나 현재 요청과 맞지 않습니다.")
                val raw=transport.read(connection,ExternalAgentContract.MAX_WIRE_BYTES)
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString()
            }.also { currentCoroutineContext().ensureActive() }
        }catch(error:SocketTimeoutException){
            currentCoroutineContext().ensureActive()
            throw PcAgentBridgeTimeout(timeoutStage(path,method),error)
        }finally { connection.disconnect() }
    }
    override suspend fun permitsReadRetry(sessionStatus:Boolean)=readRetryAllowed(sessionStatus)
    override suspend fun prepareReadRetry(sessionStatus:Boolean):Boolean {
        val original=captured?:return false
        val alternate=transport.recoverActiveReadRoute(original,parentRunId)
        currentCoroutineContext().ensureActive()
        val live=settings.snapshot()?:return false
        if(!live.samePair(original)||!readRetryAllowed(sessionStatus))return false
        if(alternate!=null)captured=alternate
        return true
    }
    override fun cancelNetwork(){ transport.cancel() }
}
