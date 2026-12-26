package com.nodal.app.domain.discovery

import org.junit.Assert.assertEquals
import org.junit.Test

class DiscoveryTokenProviderTest {
    @Test fun agedAutomaticTokenRotatesOnlyAfterTheLastLeaseEnds() {
        var now = 0L
        var next = 1L
        val provider = DiscoveryTokenProvider({ now }) { next++ }
        assertEquals(1L, provider.sessionStarted(rotateIfOlderThanMs = 120_000))
        now = 120_000
        assertEquals(1L, provider.sessionStarted(rotateIfOlderThanMs = 120_000))
        provider.sessionEnded()
        provider.sessionEnded()
        assertEquals(2L, provider.sessionStarted(rotateIfOlderThanMs = 120_000))
        provider.sessionEnded()
    }

    @Test fun generatesEightByteTokenOnFirstStart() {
        var generated = 0
        val provider = DiscoveryTokenProvider({ 0L }, newToken = {
            generated++
            0x0102030405060708L
        })

        assertEquals(0, generated)
        val token = provider.sessionStarted()
        assertEquals(0x0102030405060708L, token)
        assertEquals(1, generated)
        assertEquals(Long.SIZE_BYTES, DiscoveryProtocol.encode(token).size - 1)
        provider.sessionEnded()
    }

    @Test fun graceStartsWhenLastSessionEndsAndRotatesAtTheBoundary() {
        var now = 0L
        var nextToken = 10L
        val provider = DiscoveryTokenProvider({ now }, inactivityGraceMs = 30_000) { nextToken++ }

        assertEquals(10L, provider.sessionStarted())
        now = 120_000
        assertEquals(10L, provider.sessionStarted())
        provider.sessionEnded()
        provider.sessionEnded()
        now += 29_999
        assertEquals(10L, provider.sessionStarted())
        provider.sessionEnded()
        now += 30_000
        assertEquals(11L, provider.sessionStarted())
        provider.sessionEnded()
    }
}
