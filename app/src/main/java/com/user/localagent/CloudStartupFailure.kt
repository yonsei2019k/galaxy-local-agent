package com.user.localagent

import com.user.localagent.compute.PcRegistrationOffline
import com.user.localagent.compute.PcUnavailable
import com.user.localagent.externalagent.PcAgentBridgeTimeout
import com.user.localagent.externalagent.PcAgentBridgeRejected
import com.user.localagent.externalagent.PcAgentProviderBusy
import com.user.localagent.externalagent.ProviderProgress
import java.io.IOException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal enum class CloudStartupStage(val logStage:String,val label:String) {
    REGISTER("cloud_register","PC에 작업을 접수하지 못함"),
    PREPARE("cloud_prepare","AI에 보낼 작업을 준비하지 못함"),
    LAUNCH("cloud_launch","PC에서 AI 시작을 확인하지 못함"),
    WAIT_FOR_RESPONSE("cloud_first_response","AI가 응답하기 전에 멈춤");

    companion object {
        private val responseStages=setOf("tool_running","tool_returned","answering")

        fun responseObserved(status:JsonObject,progress:ProviderProgress?):Boolean =
            status["report"]?.let { it!=JsonNull }==true ||
                progress?.stage in responseStages
    }
}

internal class CloudStartupFailure(val stage:CloudStartupStage,cause:Exception):IOException(stage.label,cause) {
    val code:String = when(cause) {
        is PcAgentBridgeTimeout -> cause.stageCode
        is PcAgentProviderBusy -> "PROVIDER_BUSY"
        is PcAgentBridgeRejected -> cause.code
        is PcRegistrationOffline -> if(stage==CloudStartupStage.REGISTER)REGISTER_OFFLINE else stage.logStage+"_PcUnavailable"
        is PcUnavailable -> if(stage==CloudStartupStage.REGISTER)"PC_REGISTER_UNCONFIRMED" else stage.logStage+"_"+cause.javaClass.simpleName
        else -> cause.message?.takeIf {it in localCodes}?:stage.logStage+"_"+cause.javaClass.simpleName
    }

    companion object {
        const val REGISTER_OFFLINE="pc_register_offline_before_send"
        const val LEGACY_REGISTER_UNAVAILABLE="cloud_register_PcUnavailable"
        private val localCodes=setOf("INVALID_OFFICE_PERSONA","PRIVATE_CLOUD_INPUT",
            "BRIDGE_OWNER_REQUEST_CHANGED","BRIDGE_PAIRING_CHANGED")
    }
}

/** A checkpoint write during teardown must not hide the task's first error. */
internal inline fun preserveCloudFailure(primary:Exception?,recordCleanup:(Exception)->Unit,cleanup:()->Unit) {
    try {
        cleanup()
    } catch(error:Exception) {
        if(primary==null)throw error
        recordCleanup(error)
    }
}
