package com.user.localagent.externalagent

import com.user.localagent.QueuedChatRequest
import com.user.localagent.data.ChatAccessScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CodexRoomSessionTest {
    private val request = QueuedChatRequest(
        "run", "room", "branch", "project", "first", ExternalAgentSettings.MODEL_ID, false,
        emptyList(), "message", capturedPcRevision = 4, allowExternalAgent = true, externalAgentRevision = 5,
    )
    private val scope = ChatAccessScope("room", "project", "scope", false, 1)

    @Test fun repeatedRequestsAndDifferentWorkModesKeepTheSameSession() {
        val first = codexRoomSessionKey(request, scope, 2, true)
        val later = request.copy(runId = "later", text = "follow-up", userMessageId = "new", mode = "debug")
        assertEquals(first, codexRoomSessionKey(later, scope, 2, true))
    }

    @Test fun branchProjectAndAuthorityChangesRotateTheSession() {
        val first = codexRoomSessionKey(request, scope, 2, true)
        assertNotEquals(first, codexRoomSessionKey(request.copy(branchId = "new"), scope, 2, true))
        assertNotEquals(first, codexRoomSessionKey(request, scope.copy(threadRevision = 2), 2, true))
        assertNotEquals(first, codexRoomSessionKey(request, scope, 3, true))
        assertNotEquals(first, codexRoomSessionKey(request, scope, 2, false))
        assertNotEquals(first, codexRoomSessionKey(request.copy(externalAgentRevision = 6), scope, 2, true))
    }
}
