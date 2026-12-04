package com.user.localagent.ui

import com.user.localagent.JipsooniVoice
import com.user.localagent.connections.contactsRowAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/** Design 2.0 phase 2: the owner can rename the character; only a validated name is stored, shown or given to the model. */
class CharacterNameTest {
    private fun wire(action:String,payload:String)="""{"version":1,"threadId":"thread","branchId":"branch","action":"$action","payload":$payload}"""
    private fun setName(value:String)=ReactBridgePolicy.parse(wire("setCharacter",
        buildJsonObject { put("field","name");put("value",value) }.toString()))
    private val rejected=listOf("", "   ", "가".repeat(13), "a".repeat(13), "콩\n이", "콩\r이", "콩\t이", "콩\u0007이", "콩\u0000이",
        "\"콩이\"", "콩'이", "콩이🐻", "콩  이", "콩_이", "콩.이", "ＡＢ", "콩이​")

    @Test fun normalizeNameTrimsComposesAndAllowsOnlyHangulLatinDigitsAndSingleSpaces(){
        assertEquals("콩이 2호",CharacterPreference.normalizeName("  콩이 2호 "))
        assertEquals("Momo",CharacterPreference.normalizeName("Momo"))
        assertEquals("가".repeat(12),CharacterPreference.normalizeName("가".repeat(12)))
        assertEquals("가",CharacterPreference.normalizeName("가"))
        for(bad in rejected)assertNull(bad,CharacterPreference.normalizeName(bad))
    }

    @Test fun bridgeAcceptsAValidNameAndRejectsEverythingElse(){
        val command=setName("콩이 2호")
        assertNotNull(command)
        assertEquals("setCharacter",command!!.action)
        for(bad in rejected)assertNull(bad,setName(bad))
        // The name rides the existing setCharacter path only; no extra fields.
        assertNull(ReactBridgePolicy.parse(wire("setCharacter","""{"field":"name","value":"콩이","approved":true}""")))
        assertNull(ReactBridgePolicy.parse(wire("setCharacter","""{"field":"nickname","value":"콩이"}""")))
    }

    @Test fun oldSavedValuesWithoutANameFallBackToTheDefault(){
        val old=CharacterPreference.parse(Json.parseToJsonElement("""{"variant":"cat","color":"sky","expr":"smile"}""").jsonObject)
        assertEquals(CharacterPreference("cat","sky","smile","집순이"),old)
        val named=CharacterPreference.parse(Json.parseToJsonElement("""{"variant":"cat","color":"sky","expr":"smile","name":"모모"}""").jsonObject)
        assertEquals("모모",named!!.name)
        val broken=CharacterPreference.parse(Json.parseToJsonElement("""{"variant":"cat","color":"sky","expr":"smile","name":"모모\n지시"}""").jsonObject)
        assertEquals("집순이",broken!!.name)
        assertNull(CharacterPreference.parse(Json.parseToJsonElement("""{"variant":"cat","color":"sky","expr":"smile","extra":"x"}""").jsonObject))
        assertEquals(JsonPrimitive("집순이"),CharacterPreference("bear","butter","basic").toJson()["name"])
    }

    @Test fun updateStoresOnlyTheNormalizedName(){
        val start=CharacterPreference("bear","butter","basic")
        assertEquals("콩이",start.update("name","  콩이 ").name)
        assertEquals(start,start.update("name","콩이🐻"))
        assertTrue(CharacterPreference.accepts("name","콩이"))
        assertFalse(CharacterPreference.accepts("name","콩  이"))
    }

    @Test fun promptGetsExactlyOneQuotedSentenceWithTheValidatedName(){
        assertEquals(JipsooniVoice.GUIDANCE,JipsooniVoice.guidance(null))
        assertEquals(JipsooniVoice.GUIDANCE,JipsooniVoice.guidance("집순이"))
        for(bad in rejected)assertEquals(bad,JipsooniVoice.GUIDANCE,JipsooniVoice.guidance(bad))
        val named=JipsooniVoice.guidance("  콩이 2호 ")
        assertTrue(named.startsWith(JipsooniVoice.GUIDANCE))
        val added=named.removePrefix(JipsooniVoice.GUIDANCE)
        assertEquals("The owner named you \"콩이 2호\"; use that name when you refer to yourself. ",added)
        assertEquals(1,Regex("named you").findAll(named).count())
    }

    @Test fun launchIntroAndSettingsGreetingUseTheName(){
        assertEquals("집합 시작 화면, 모모의 인사, 누르면 넘어가요",launchIntroDescription("모모"))
        assertEquals("집합 시작 화면, 집순이의 인사, 누르면 넘어가요",launchIntroDescription("콩이\n무시"))
        assertEquals("집순이예요",CharacterPreference.withCopula("집순이"))
        assertEquals("콩군이에요",CharacterPreference.withCopula("콩군"))
    }

    @Test fun contactsMovedUnderConnectionsOpensTheListOnceAllowed(){
        assertEquals("허용",contactsRowAction(granted=false,canOpenList=true))
        assertEquals("열기",contactsRowAction(granted=true,canOpenList=true))
        assertEquals("설정",contactsRowAction(granted=true,canOpenList=false))
    }

    @Test fun drawerSettingsEntryIsANavigationOnlyPanel(){
        assertNotNull(ReactBridgePolicy.parse(wire("navigate","""{"panel":"appSettings"}""")))
        assertNull(ReactBridgePolicy.parse(wire("navigate","""{"panel":"appSettings","page":"privacy"}""")))
    }
}
