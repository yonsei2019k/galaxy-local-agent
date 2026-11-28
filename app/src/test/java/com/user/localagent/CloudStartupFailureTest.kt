package com.user.localagent

import com.user.localagent.core.AssistantPolicy
import com.user.localagent.externalagent.PcAgentBridgeTimeout
import com.user.localagent.externalagent.ProviderProgress
import java.net.SocketTimeoutException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class CloudStartupFailureTest {
    @Test fun ordinaryGuidanceFitsWithRoomForWorkSpecificInstructions() {
        val text=JipsooniVoice.GUIDANCE+JipsooniVoice.TASK_GUIDANCE+" "+AssistantPolicy.PUBLIC_ASSISTANT_ANSWER
        assertTrue(text.length<=5000)
        assertEquals(text,text.trim())
        assertFalse(text.any(Char::isISOControl))
    }

    @Test fun acceptingTheLaunchDoesNotCountAsTheModelResponding() {
        val starting=buildJsonObject { put("state","RUNNING");put("report",JsonNull) }
        assertFalse(CloudStartupStage.responseObserved(starting,null))
        assertFalse(CloudStartupStage.responseObserved(starting,ProviderProgress(1,"planning",50,0)))
        assertTrue(CloudStartupStage.responseObserved(starting,ProviderProgress(2,"answering",100,0)))
    }

    @Test fun startupTimeoutKeepsTheOriginalCodeAndSafeLabel() {
        val timeout=PcAgentBridgeTimeout("PC_BRIDGE_TIMEOUT_POST_LAUNCH",SocketTimeoutException("private diagnostic"))
        val failure=CloudStartupFailure(CloudStartupStage.LAUNCH,timeout)
        assertEquals("PC_BRIDGE_TIMEOUT_POST_LAUNCH",failure.code)
        assertSame(timeout,failure.cause)
        assertFalse(failure.message.orEmpty().contains("private diagnostic"))
    }

    @Test fun checkpointCleanupCannotHideTheFirstFailure() {
        val primary=CloudStartupFailure(CloudStartupStage.LAUNCH,IllegalStateException())
        val cleanup=IllegalStateException("checkpoint persistence failed")
        var cleanupRecorded:Exception?=null
        val returned=runCatching {
            try {
                throw primary
            } finally {
                preserveCloudFailure(primary,{cleanupRecorded=it}){throw cleanup}
            }
        }.exceptionOrNull()
        assertSame(primary,returned)
        assertSame(cleanup,cleanupRecorded)
        assertSame(cleanup,runCatching {preserveCloudFailure(null,{fail()}){throw cleanup}}.exceptionOrNull())
    }
}
