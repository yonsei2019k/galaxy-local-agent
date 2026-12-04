package com.user.localagent.connections

import com.google.android.gms.common.api.CommonStatusCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleAccountRecoveryTest {
    @Test fun transientAuthorizationErrorsAreNotReportedAsSignInRequired() {
        assertEquals(503, googleAuthorizationStatus(CommonStatusCodes.NETWORK_ERROR))
        assertEquals(504, googleAuthorizationStatus(CommonStatusCodes.TIMEOUT))
        assertEquals(401, googleAuthorizationStatus(CommonStatusCodes.SIGN_IN_REQUIRED))
    }

    @Test fun identityServiceKeepsUnavailableAndRevokedResponsesDistinct() {
        val quota = assertThrows(GoogleIdentityUnavailable::class.java) {
            GoogleAccountIdentity.verifyStatus(429, true)
        }
        assertEquals(429, quota.status)
        assertTrue(quota.hasRetryAfter)

        val unavailable = assertThrows(GoogleIdentityUnavailable::class.java) {
            GoogleAccountIdentity.verifyStatus(503, false)
        }
        assertEquals(503, unavailable.status)
        assertFalse(unavailable.hasRetryAfter)
        assertThrows(GoogleAuthorizationRejected::class.java) {
            GoogleAccountIdentity.verifyStatus(401, false)
        }
        GoogleAccountIdentity.verifyStatus(200, false)
    }
}
