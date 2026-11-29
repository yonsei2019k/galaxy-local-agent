package com.user.localagent.connections

import com.user.localagent.core.connections.ConnectedService
import com.user.localagent.core.connections.ConnectedService.*
import org.junit.Assert.*
import org.junit.Test

class ConnectionPresentationTest {
    @Test fun badgesSeparateStoredAccessFromVerificationAndConfiguration(){
        assertEquals(ConnectionBadge.DISCONNECTED,connectionBadge(false,false,true))
        val saved=connectionBadge(true,false,true)
        assertEquals(ConnectionBadge.SAVED,saved)
        assertEquals("연결됨",saved.label)
        assertTrue(saved.linked)
        assertEquals(ConnectionBadge.CONNECTED,connectionBadge(true,true,true))
        assertEquals(ConnectionBadge.RECONNECT,connectionBadge(true,true,true,reconnectRequired=true))
        assertFalse(ConnectionBadge.RECONNECT.linked)
        assertEquals(ConnectionBadge.CHECK,connectionBadge(true,true,false))
        assertEquals(ConnectionBadge.CHECK,connectionBadge(null,false,true))
    }

    @Test fun screenAccessRequiresSystemGrantAgentSwitchAndLiveBridge(){
        assertEquals("Android에서 허용 필요",screenAccessCaption(false,true,true))
        assertEquals("집순이에서 켜기 필요",screenAccessCaption(true,false,true))
        assertEquals("서비스 다시 연결 필요",screenAccessCaption(true,true,false))
        assertEquals("허용됨",screenAccessCaption(true,true,true))
    }

    @Test fun generalEntryStartsAtHomeAndExplicitServiceRetainsItsIdentity(){
        assertNull(connectionStartPage(null))
        assertNull(connectionStartPage("unknown"))
        assertEquals(GMAIL.id,connectionStartPage(GMAIL.id))
        assertEquals(NOL_CONNECTION_ID,connectionStartPage(NOL_CONNECTION_ID))
        assertEquals(ConnectedService.entries.toSet(),serviceGroups.flatMap {it.second}.toSet())
        assertEquals(ConnectedService.entries.size,serviceGroups.sumOf {it.second.size})
    }

    @Test fun onlyVisibleSecretFormsRequireWindowProtection(){
        val disconnected=ServiceConnectionState(ConnectionBadge.DISCONNECTED,configured=true,loaded=true)
        val connected=disconnected.copy(connected=true)
        assertTrue(connectionSecretVisible(TELEGRAM,disconnected,false))
        assertTrue(connectionSecretVisible(NAVER_MAIL,connected,true))
        assertFalse(connectionSecretVisible(TELEGRAM,connected,false))
        assertFalse(connectionSecretVisible(TELEGRAM,disconnected.copy(loaded=false),false))
        for(service in listOf(GMAIL,X_BOOKMARKS,OUTLOOK_MAIL))
            assertFalse(connectionSecretVisible(service,disconnected,true))
    }
}

