package coredevices.libmote.sync

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class SelectTimeoutDiagTest {
    private val a = Channel<ByteArray>(Channel.UNLIMITED)
    private val b = Channel<ByteArray>(Channel.UNLIMITED)

    private suspend fun selectBoth(): Pair<ByteArray, Boolean> = select {
        a.onReceive { it to true }
        b.onReceive { it to false }
    }

    @Test
    fun t1_receiveTimesOutOrNull() = runTest {
        println("DIAG t1 start")
        println("DIAG t1 ${withTimeoutOrNull(10.seconds) { a.receive() }}")
    }

    @Test
    fun t2_selectOneClauseTimesOutOrNull() = runTest {
        println("DIAG t2 start")
        println("DIAG t2 ${withTimeoutOrNull(10.seconds) { select<ByteArray> { a.onReceive { it } } }}")
    }

    @Test
    fun t3_selectTwoClausesWithTimeoutCaught() = runTest {
        println("DIAG t3 start")
        try {
            withTimeout(10.seconds) { selectBoth() }
        } catch (e: TimeoutCancellationException) {
            println("DIAG t3 caught")
        }
    }

    @Test
    fun t4_selectTwoClausesTimesOutOrNull() = runTest {
        println("DIAG t4 start")
        println("DIAG t4 ${withTimeoutOrNull(10.seconds) { selectBoth() }}")
    }

    @Test
    fun t5_selectAfterReceivingThenTimesOut() = runTest {
        println("DIAG t5 start")
        a.send(ByteArray(4))
        println("DIAG t5 got ${selectBoth().second}")
        println("DIAG t5 ${withTimeoutOrNull(10.seconds) { selectBoth() }}")
    }

    @Test
    fun t6_selectWithFlowCollectorsTimesOutOrNull() = runTest {
        println("DIAG t6 start")
        val fa = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4096)
        val fb = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4096)
        val ja = backgroundScope.launch { fa.collect { a.send(it) } }
        val jb = backgroundScope.launch { fb.collect { b.send(it) } }
        testScheduler.runCurrent()
        repeat(20) { fa.emit(ByteArray(244)) }
        repeat(20) { selectBoth() }
        println("DIAG t6 drained")
        println("DIAG t6 ${withTimeoutOrNull(10.seconds) { selectBoth() }}")
        ja.cancel()
        jb.cancel()
    }
}
