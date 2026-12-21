package bluebit.fitbit.session

import bluebit.fitbit.diagnostics.GattlinkTxSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Inspire3GattlinkTxPipelineTest {

    @Test
    fun `production pipeline serializes one outstanding GATT write at a time`() {
        val submitted = mutableListOf<Pair<Int, ByteArray>>()
        var status = 0
        val pipeline = Inspire3GattlinkTxPipeline(
            submitWrite = { seq, data ->
                submitted += seq to data
                status
            },
            nowMs = { 100L },
        )

        assertEquals(0, pipeline.enqueue(byteArrayOf(0x01)))
        assertEquals(0, pipeline.enqueue(byteArrayOf(0x02)))
        assertEquals(1, submitted.size)
        assertEquals(2, pipeline.outstanding())
        assertEquals(1, pipeline.inFlightSeq())
        assertEquals(1, pipeline.queueDepth())

        val completion = pipeline.onWriteCompleted(0)
        val completed = assertIs<GattlinkTxSerializer.CompletionResult.Completed>(completion)
        assertEquals(1, completed.write.seq)
        assertEquals(2, completed.nextSubmitted?.seq)
        assertEquals(2, submitted.size)
        assertEquals(1, pipeline.outstanding())
    }

    @Test
    fun `platform refusal fails closed for subsequent frames`() {
        val pipeline = Inspire3GattlinkTxPipeline(
            submitWrite = { _, _ -> 133 },
            nowMs = { 100L },
        )

        assertEquals(133, pipeline.enqueue(byteArrayOf(0x01)))
        assertTrue(pipeline.isFailed())
        assertEquals(Inspire3GattlinkTxPipeline.TX_STATUS_TRANSPORT_FAILED, pipeline.enqueue(byteArrayOf(0x02)))
        assertEquals(0, pipeline.outstanding())
    }

    @Test
    fun `non-success completion fails closed and drops queued frames`() {
        val pipeline = Inspire3GattlinkTxPipeline(
            submitWrite = { _, _ -> 0 },
            nowMs = { 100L },
        )
        assertEquals(0, pipeline.enqueue(byteArrayOf(0x01)))
        assertEquals(0, pipeline.enqueue(byteArrayOf(0x02)))

        val result = pipeline.onWriteCompleted(1)

        val failed = assertIs<GattlinkTxSerializer.CompletionResult.Failed>(result)
        assertEquals(1, failed.write.seq)
        assertEquals(1, failed.status)
        assertEquals(listOf(2), failed.dropped.map { it.seq })
        assertTrue(pipeline.isFailed())
        assertEquals(Inspire3GattlinkTxPipeline.TX_STATUS_TRANSPORT_FAILED, pipeline.enqueue(byteArrayOf(0x03)))
        assertEquals(0, pipeline.outstanding())
    }

    @Test
    fun `timeout and abort report abandoned frames and reset allows a fresh session`() {
        val pipeline = Inspire3GattlinkTxPipeline(
            submitWrite = { _, _ -> 0 },
            nowMs = { 100L },
        )
        assertEquals(0, pipeline.enqueue(byteArrayOf(0x01)))
        val timedOut = pipeline.timeout(pipeline.inFlightSeq()!!)
        assertEquals(1, timedOut?.write?.seq)
        assertTrue(pipeline.isFailed())

        pipeline.reset()
        assertEquals(0, pipeline.enqueue(byteArrayOf(0x02)))
        val aborted = pipeline.abort("session shutdown")
        assertEquals(1, aborted.size)
        assertTrue(pipeline.isFailed())
    }
}
