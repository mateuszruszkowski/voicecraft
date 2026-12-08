package dev.voicecraft.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.io.EOFException

class TailscaleRecoveryTest {
    private val offline = RelayApi.Outcome(error = "offline", canRetryRecording = true)

    @Test fun startsVpnAndRetriesOnceOnlyAfterConnection() = runBlocking {
        val actions = mutableListOf<String>()
        val result = recoverUnsentRecording(
            offline, VpnState.OFF, VpnState.OFF, { actions += "waiting" },
            { actions += "connect"; true },
            { actions += "retry"; RelayApi.Outcome(text = "tekst") }
        )
        assertEquals(listOf("connect", "waiting", "retry"), actions)
        assertEquals("tekst", result.text)
    }

    @Test fun avoidsRestartWhenVpnConnectedDuringFirstAttempt() = runBlocking {
        val result = recoverUnsentRecording(
            offline, VpnState.OFF, VpnState.TAILSCALE, {},
            { error("must not restart VPN") }, { RelayApi.Outcome(text = "ok") }
        )
        assertEquals("ok", result.text)
    }

    @Test fun anotherVpnOrAlreadyConnectedUnreachableRelayIsLeftAlone() = runBlocking {
        for (now in listOf(VpnState.OTHER, VpnState.TAILSCALE)) {
            val result = recoverUnsentRecording(
                offline, VpnState.TAILSCALE, now, { error("must not wait") },
                { error("must not change VPN") }, { error("must not send again") }
            )
            assertTrue(result.canRetryRecording)
        }
    }

    @Test fun noRetryAfterResponseOrUncertainDelivery() = runBlocking {
        val error = RelayApi.Outcome(error = "HTTP 503", retryable = true)
        val result = recoverUnsentRecording(
            error, VpnState.OFF, VpnState.OFF, { error("must not wait") },
            { error("must not change VPN") }, { error("must not send again") }
        )
        assertEquals(error, result)
    }

    @Test fun readinessTimeoutKeepsUnsentRecordingRetryable() = runBlocking {
        val result = recoverUnsentRecording(offline, VpnState.OFF, VpnState.OFF, {}, { true }, { null })
        assertNull(result.text)
        assertTrue(result.canRetryRecording)
    }

    @Test fun automaticWakeDistinguishesTailnetFromCustomLanTargets() {
        for (host in listOf("rogo", "studio", "new.example.ts.net", "100.64.0.1", "100.127.255.254", "[fd7a:115c:a1e0::3]")) {
            assertTrue(host, TailscaleRecovery.isKnownTailnetRelay("http://$host:8893"))
        }
        for (host in listOf("custom", "localhost", "100.63.255.255", "100.128.0.0", "192.168.1.3", "relay.example.org")) {
            assertFalse(host, TailscaleRecovery.isKnownTailnetRelay("http://$host:8893"))
        }
        assertTrue(TailscaleRecovery.isTailnetRelay("http://custom:8893"))
        assertFalse(TailscaleRecovery.isTailnetRelay("http://localhost:8893"))
    }

    @Test fun transportFailuresMustPrecedeUploadToTriggerRecovery() {
        assertTrue(RelayApi.isConnectFailure(UnknownHostException()))
        assertTrue(RelayApi.isConnectFailure(SocketTimeoutException()))
        assertFalse(RelayApi.isConnectFailure(EOFException()))
    }
}
