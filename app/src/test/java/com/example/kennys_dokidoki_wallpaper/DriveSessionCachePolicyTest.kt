package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveSessionCachePolicyTest {

    @Test
    fun classifiesFreshRefreshSoonAndExpiredSessions() {
        val now = 1_000_000L
        val fp = DriveSessionCachePolicy.fingerprint("https://script.google.com/macros/s/abc/exec", "tok123")
        val fresh = DriveSessionCachePolicy.StoredSession(
            fingerprint = fp,
            session = DriveDirectSession(
                accessToken = "ya29.fresh",
                folderIds = mapOf(VaultMediaCategory.IMAGES to "img_dir"),
                expiresAtMs = now + DriveSessionCachePolicy.PROACTIVE_REFRESH_MARGIN_MS + 60_000L
            )
        )
        val soon = fresh.copy(
            session = fresh.session.copy(
                expiresAtMs = now + DriveSessionCachePolicy.PROACTIVE_REFRESH_MARGIN_MS - 1_000L
            )
        )
        val expired = fresh.copy(
            session = fresh.session.copy(expiresAtMs = now)
        )

        assertEquals(SessionCacheState.FRESH, DriveSessionCachePolicy.evaluate(fresh, fp, now))
        assertEquals(SessionCacheState.REFRESH_SOON, DriveSessionCachePolicy.evaluate(soon, fp, now))
        assertEquals(SessionCacheState.EXPIRED, DriveSessionCachePolicy.evaluate(expired, fp, now))
        assertEquals(SessionCacheState.EXPIRED, DriveSessionCachePolicy.evaluate(null, fp, now))
    }

    @Test
    fun invalidatesWhenCredentialsFingerprintChanges() {
        val now = 1_000_000L
        val fpA = DriveSessionCachePolicy.fingerprint("https://script.google.com/a", "tokA")
        val fpB = DriveSessionCachePolicy.fingerprint("https://script.google.com/a", "tokB")
        assertNotEquals(fpA, fpB)

        val stored = DriveSessionCachePolicy.StoredSession(
            fingerprint = fpA,
            session = DriveDirectSession("ya29.a", emptyMap(), now + 3_600_000L)
        )
        assertEquals(SessionCacheState.EXPIRED, DriveSessionCachePolicy.evaluate(stored, fpB, now))
    }

    @Test
    fun reuseAndWarmUpDecisionsFollowModeAndState() {
        assertTrue(DriveSessionCachePolicy.shouldReuse(SessionCacheState.FRESH, SessionFetchMode.USE_CACHE))
        assertTrue(DriveSessionCachePolicy.shouldReuse(SessionCacheState.REFRESH_SOON, SessionFetchMode.USE_CACHE))
        assertFalse(DriveSessionCachePolicy.shouldReuse(SessionCacheState.EXPIRED, SessionFetchMode.USE_CACHE))
        assertFalse(DriveSessionCachePolicy.shouldReuse(SessionCacheState.FRESH, SessionFetchMode.FORCE_REFRESH))

        assertFalse(DriveSessionCachePolicy.shouldWarmUp(SessionCacheState.FRESH))
        assertTrue(DriveSessionCachePolicy.shouldWarmUp(SessionCacheState.REFRESH_SOON))
        assertTrue(DriveSessionCachePolicy.shouldWarmUp(SessionCacheState.EXPIRED))
    }

    @Test
    fun serializesAndRestoresStoredSessionLosslessly() {
        val fp = DriveSessionCachePolicy.fingerprint("https://script.google.com/x", "secret")
        val original = DriveSessionCachePolicy.StoredSession(
            fingerprint = fp,
            session = DriveDirectSession(
                accessToken = "ya29.token_value",
                folderIds = mapOf(
                    VaultMediaCategory.IMAGES to "folder_img",
                    VaultMediaCategory.THUMBNAILS to "folder_thumb",
                    VaultMediaCategory.DIARY to "folder_diary"
                ),
                expiresAtMs = 9_999_999L
            )
        )

        val raw = DriveSessionCachePolicy.serialize(original)
        val restored = DriveSessionCachePolicy.deserialize(raw)
        assertNotNull(restored)
        assertEquals(original, restored)
        assertNull(DriveSessionCachePolicy.deserialize("{invalid"))
        assertNull(DriveSessionCachePolicy.deserialize(""))
    }

    @Test
    fun detectsHttp401AuthErrorsForAutomaticRetry() {
        assertTrue(DriveSessionCachePolicy.isAuthError("Drive API メタデータ取得エラー (HTTP 401): Invalid Credentials"))
        assertTrue(DriveSessionCachePolicy.isAuthError("Unauthorized access"))
        assertFalse(DriveSessionCachePolicy.isAuthError("Drive API 一覧取得エラー (HTTP 500): Internal Error"))
        assertFalse(DriveSessionCachePolicy.isAuthError(null))
    }

    @Test
    fun classifiesTransientRetryableErrorsAndBackoffDelays() {
        assertTrue(DriveSessionCachePolicy.isTransientRetryableError(java.io.IOException("Drive API error (HTTP 429): Too Many Requests")))
        assertTrue(DriveSessionCachePolicy.isTransientRetryableError(java.io.IOException("Drive API error (HTTP 503): Service Unavailable")))
        assertTrue(DriveSessionCachePolicy.isTransientRetryableError(java.io.IOException("Drive API error (HTTP 500): Backend Error")))
        assertTrue(
            DriveSessionCachePolicy.isTransientRetryableError(
                java.io.IOException("Drive API error (HTTP 403): {\"reason\":\"userRateLimitExceeded\"}")
            )
        )
        assertTrue(DriveSessionCachePolicy.isTransientRetryableError(java.net.SocketTimeoutException("Read timed out")))

        assertFalse(DriveSessionCachePolicy.isTransientRetryableError(java.io.IOException("Drive API error (HTTP 401): Unauthorized")))
        assertFalse(DriveSessionCachePolicy.isTransientRetryableError(java.io.IOException("Drive API error (HTTP 404): File not found")))
        assertFalse(DriveSessionCachePolicy.isTransientRetryableError(java.io.IOException("Drive API error (HTTP 403): insufficientFilePermissions")))
        assertFalse(DriveSessionCachePolicy.isTransientRetryableError(java.net.UnknownHostException("offline")))

        assertEquals(1_000L, DriveSessionCachePolicy.retryDelayMs(0))
        assertEquals(2_000L, DriveSessionCachePolicy.retryDelayMs(1))
        assertEquals(4_000L, DriveSessionCachePolicy.retryDelayMs(2))
        assertEquals(8_000L, DriveSessionCachePolicy.retryDelayMs(3))
        assertEquals(16_000L, DriveSessionCachePolicy.retryDelayMs(4))
        assertEquals(16_000L, DriveSessionCachePolicy.retryDelayMs(8))
    }
}
