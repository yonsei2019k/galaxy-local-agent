package com.user.localagent.externalagent

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProviderProgressTest {
    private fun value()=buildJsonObject{put("sequence",1);put("stage","tool_returned");put("elapsedMs",900);put("calls",1);put("toolName","read_screen")}
    @Test fun validMetadataHasHostLabelAndLegacyAbsenceIsAllowed(){
        val parsed=ProviderProgress.parse(value())!!
        assertEquals("도구 응답 확인 중",parsed.label);assertEquals("read_screen",parsed.toolName)
        val limited=JsonObject((value()-"toolName")+mapOf("stage" to JsonPrimitive("rate_limited"),"calls" to JsonPrimitive(0)))
        assertEquals("요청이 몰려 AI 서비스 응답을 기다리는 중",ProviderProgress.parse(limited)?.label)
        assertNull(ProviderProgress.parse(null));assertNull(ProviderProgress.parse(JsonNull))
    }
    @Test fun unknownStagesTextAndOutOfBoundsMetadataNeverBecomeDisplayProgress(){
        for((key,bad) in listOf("stage" to JsonPrimitive("private reasoning"),"toolName" to JsonPrimitive("arbitrary text"),
            "sequence" to JsonPrimitive(-1),"elapsedMs" to JsonPrimitive(3_600_001),"calls" to JsonPrimitive("1"),"thought" to JsonPrimitive("private")))
            assertNull(ProviderProgress.parse(JsonObject(value()+mapOf(key to bad))))
    }
    @Test fun preparingAnAnswerDoesNotClaimPlanningOrVerification(){
        assertEquals("답변 준비 중",ProviderProgress(1,"starting",0,0).label)
        assertEquals("답변 준비 중",ProviderProgress(2,"planning",10,0).label)
        assertEquals("답변 작성 중",ProviderProgress(3,"verifying",20,0).label)
        assertEquals("확인한 내용 정리 중",ProviderProgress(4,"verifying",30,1).label)
    }
}
