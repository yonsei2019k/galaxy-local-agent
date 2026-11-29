package com.user.localagent.connections

import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.core.connections.ConnectedService.*
import com.user.localagent.runtime.R
import com.user.localagent.ui.ZipStatus
import com.user.localagent.ui.ZipStatusTone
import org.junit.Assert.*
import org.junit.Test

class ConnectionStatusDisplayTest {
    private fun state(badge:ConnectionBadge)=ServiceConnectionState(badge,loaded=true)
    private val google=serviceGroups.first { it.first=="Google" }.second
    private val microsoft=serviceGroups.first { it.first=="Microsoft" }.second

    @Test fun everyBadgeHasOneChipTone(){
        assertEquals(ZipStatusTone.Positive,connectionStatusTone(ConnectionBadge.CONNECTED))
        assertEquals(ZipStatusTone.Positive,connectionStatusTone(ConnectionBadge.SAVED))
        assertEquals(ZipStatusTone.Attention,connectionStatusTone(ConnectionBadge.CHECK))
        assertEquals(ZipStatusTone.Neutral,connectionStatusTone(ConnectionBadge.DISCONNECTED))
        assertEquals(ZipStatusTone.Neutral,connectionStatusTone(ConnectionBadge.PERMISSION))
        ConnectionBadge.entries.forEach { assertEquals(it.label,it.status().label) }
    }

    @Test fun phonePermissionRowsUseTheSameChipWords(){
        assertEquals(ZipStatus("허용됨",ZipStatusTone.Positive),permissionStatus(true))
        assertEquals(ZipStatus("허용 필요",ZipStatusTone.Neutral),permissionStatus(false))
    }

    @Test fun googleAndMicrosoftAreTheCollapsedAccountGroups(){
        assertEquals(setOf("Google","Microsoft"),collapsedServiceGroups)
        assertTrue(collapsedServiceGroups.all { name-> serviceGroups.any { it.first==name } })
        assertEquals(11,google.size)
        assertEquals(listOf(OUTLOOK_MAIL,OUTLOOK_CALENDAR),microsoft)
    }

    @Test fun groupSummaryCountsLinkedServicesFromTheRowStates(){
        val states=google.associateWith { state(ConnectionBadge.CHECK) }.toMutableMap()
        states[CALENDAR]=state(ConnectionBadge.CONNECTED)
        states[TASKS]=state(ConnectionBadge.SAVED)
        assertEquals(ZipStatus("2개 연결됨",ZipStatusTone.Positive),serviceGroupStatus(google,states))
    }

    @Test fun groupWithoutLinksShowsSoftCheckOrNeutralDisconnected(){
        val check=google.associateWith { state(ConnectionBadge.DISCONNECTED) }.toMutableMap()
        check[GMAIL]=state(ConnectionBadge.CHECK)
        assertEquals(ZipStatus("확인 필요",ZipStatusTone.Attention),serviceGroupStatus(google,check))
        val off=microsoft.associateWith { state(ConnectionBadge.DISCONNECTED) }
        assertEquals(ZipStatus("연결 안 됨",ZipStatusTone.Neutral),serviceGroupStatus(microsoft,off))
        // States still loading read as 확인 필요, the same default the rows use.
        assertEquals(ZipStatus("확인 필요",ZipStatusTone.Attention),serviceGroupStatus(microsoft,emptyMap()))
    }

    @Test fun aSavedAccountThatNeedsReconnectIsVisibleOnTheCollapsedGroup(){
        val states=mapOf(GMAIL to state(ConnectionBadge.RECONNECT),CALENDAR to state(ConnectionBadge.CONNECTED))
        assertEquals(ZipStatus("다시 연결 필요",ZipStatusTone.Attention),serviceGroupStatus(google,states))
    }

    @Test fun homeSummaryShowsOnlyTheLinkedCount(){
        val states=ConnectedService.entries.associateWith { state(ConnectionBadge.CHECK) }.toMutableMap()
        assertEquals(ZipStatus("연결됨 0",ZipStatusTone.Neutral),connectionHomeSummary(states))
        states[CALENDAR]=state(ConnectionBadge.CONNECTED)
        states[YOUTUBE]=state(ConnectionBadge.SAVED)
        val summary=connectionHomeSummary(states)
        assertEquals(ZipStatus("연결됨 2",ZipStatusTone.Positive),summary)
        assertFalse(summary.label.contains("확인 필요"))
    }

    @Test fun openGroupsToggleIndependently(){
        val google=toggleOpenGroup("","Google")
        assertEquals("Google",google)
        val both=toggleOpenGroup(google,"Microsoft")
        assertEquals(setOf("Google","Microsoft"),both.split('|').toSet())
        assertEquals("Microsoft",toggleOpenGroup(both,"Google"))
        assertEquals("",toggleOpenGroup("Google","Google"))
    }

    @Test fun googleServicesHaveDistinctIcons(){
        val icons=google.map(::serviceClayIcon)
        assertEquals(google.size,icons.toSet().size)
        assertNotEquals(serviceClayIcon(DRIVE),serviceClayIcon(DOCS))
        // The online calendar no longer reuses the phone calendar used by the 내 휴대폰 row.
        assertNotEquals(R.drawable.zi_clay_calendar,serviceClayIcon(CALENDAR))
        assertNotEquals(R.drawable.zi_clay_calendar,serviceClayIcon(OUTLOOK_CALENDAR))
    }
}
