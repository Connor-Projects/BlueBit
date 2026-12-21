package bluebit.fitbit.session

import bluebit.fitbit.diagnostics.DtlsProbeStateMachine
import bluebit.fitbit.diagnostics.DtlsStatusInterpretation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Inspire3DtlsHandshakeTest {

    @Test
    fun `dtls session state establishes readiness`() = runTest {
        val handshake = Inspire3DtlsHandshake(timeoutMs = 1_000L)

        val interpretation = handshake.onStatus(2, 0)
        val outcome = handshake.await()

        assertEquals(DtlsStatusInterpretation.SESSION_ESTABLISHED, interpretation)
        val established = assertIs<Inspire3DtlsHandshakeOutcome.Established>(outcome)
        assertEquals(2, established.state)
        assertEquals(0, established.code)
        assertEquals(0, established.transientErrorCount)
    }

    @Test
    fun `terminal dtls error fails immediately and late session cannot resurrect it`() = runTest {
        val handshake = Inspire3DtlsHandshake(timeoutMs = 1_000L)

        assertEquals(DtlsStatusInterpretation.ERROR, handshake.onStatus(3, -10602))
        val firstOutcome = handshake.await()
        val failed = assertIs<Inspire3DtlsHandshakeOutcome.Failed>(firstOutcome)
        assertEquals(3, failed.state)
        assertEquals(-10602, failed.code)
        assertEquals(0, failed.transientErrorCount)

        // A late TLS_STATE_SESSION cannot turn the terminal failure into success.
        assertEquals(DtlsStatusInterpretation.ERROR, handshake.onStatus(2, 0))
        val lateOutcome = assertIs<Inspire3DtlsHandshakeOutcome.Failed>(handshake.await())
        assertTrue(lateOutcome.error.contains("DTLS error"))
    }

    @Test
    fun `transient unknown identity error keeps waiting for session`() = runTest {
        val handshake = Inspire3DtlsHandshake(timeoutMs = 1_000L)

        assertEquals(
            DtlsStatusInterpretation.PENDING,
            handshake.onStatus(3, DtlsProbeStateMachine.DTLS_ERROR_UNKNOWN_IDENTITY),
        )
        assertEquals(DtlsStatusInterpretation.SESSION_ESTABLISHED, handshake.onStatus(2, 0))
        val outcome = handshake.await()

        val established = assertIs<Inspire3DtlsHandshakeOutcome.Established>(outcome)
        assertEquals(2, established.state)
        assertEquals(1, established.transientErrorCount)
    }

    @Test
    fun `missing dtls status times out with handshake diagnostics`() = runTest {
        val handshake = Inspire3DtlsHandshake(timeoutMs = 500L)

        val outcome = handshake.await()

        val timedOut = assertIs<Inspire3DtlsHandshakeOutcome.TimedOut>(outcome)
        assertEquals(500L, timedOut.timeoutMs)
        assertEquals(0, timedOut.transientErrorCount)
    }
}
