package com.user.localagent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatWebUpdatesTest {
    @Test fun keyboardResizesDoNotRepublishTheTranscript() {
        val updates = ChatWebUpdates()
        assertTrue(updates.publish("transcript"))
        for (height in listOf(720f, 630f, 510f, 510f, 720f)) {
            updates.resize(height)
            assertFalse(updates.publish("transcript"))
        }
        assertNull(updates.resize(720f))
        assertTrue(updates.publish("new answer"))
        assertTrue(updates.publish("new answer", requested = true))
        updates.reset()
        assertEquals(720f, updates.resize(720f))
        assertTrue(updates.publish("new answer"))
    }
}
