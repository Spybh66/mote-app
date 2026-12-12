package coredevices.libmote.sync

import com.russhwolf.settings.MapSettings
import coredevices.libmote.protocol.MoteCodec
import coredevices.libmote.protocol.MoteOp
import coredevices.libmote.protocol.MoteStatusCode
import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.StoredMemo
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class MoteSyncTest {
    private val dir = Path(SystemTemporaryDirectory, "mote-sync-test-${Random.nextLong().toULong()}")
    private val store = MoteMemoStore(dir)

    @AfterTest
    fun cleanUp() {
        if (!SystemFileSystem.exists(dir)) return
        SystemFileSystem.list(dir).forEach { SystemFileSystem.delete(it) }
        SystemFileSystem.delete(dir)
    }

    private class Harness(val sync: MoteSync, val mote: FakeMote)

    private fun TestScope.harness(mote: FakeMote): Harness {
        backgroundScope.launch { mote.run() }
        val settings = MapSettings()
        val pairing = MotePairing(settings, scanAdvertisements = { emptyFlow() })
        return Harness(MoteSync(store, MoteDeviceStatusStore(settings), pairing, backgroundScope), mote)
    }

    /** One connection: the protocol part of a sync pass, then the phone disconnects. */
    private suspend fun Harness.pass(): MoteSyncState {
        println("DIAG pass start")
        mote.connect()
        sync.start { sync.sync(mote, NAME) }.join()
        println("DIAG pass joined: ${sync.state.value}")
        mote.disconnect()
        return sync.state.value
    }

    private fun stored(id: Long): StoredMemo = store.memos.value.single { it.meta.memoId == id }

    private suspend fun assertSynced(mote: FakeMote, id: Long, file: ByteArray) {
        assertContentEquals(file, store.read(stored(id)))
        assertFalse(mote.hasMemo(id))
    }

    @Test
    fun syncsOpusAndPcmMemosWithV1AndV2Headers() = runTest {
        println("DIAG test syncsOpusAndPcmMemosWithV1AndV2Headers")
        val mote = FakeMote(bootCount = 7, uptimeMs = 600_000)
        val withTime = FakeMote.memo(MoteCodec.OPUS, startUnixS = 1_765_500_000, boot = 7, seed = 1)
        val v1Pcm = FakeMote.memo(MoteCodec.PCM16, version = 1, startUptimeMs = 5_000, seed = 2)
        val sameBoot = FakeMote.memo(MoteCodec.OPUS, startUptimeMs = 540_000, boot = 7, seed = 3)
        val earlierBoot = FakeMote.memo(MoteCodec.PCM16, startUptimeMs = 1_000, boot = 6, seed = 4)
        mote.addMemo(1, withTime)
        mote.addMemo(2, v1Pcm)
        mote.addMemo(3, sameBoot)
        mote.addMemo(4, earlierBoot)
        val h = harness(mote)

        val before = Clock.System.now().toEpochMilliseconds()
        assertEquals(MoteSyncState.Finished(NAME, 4), h.pass())
        val after = Clock.System.now().toEpochMilliseconds()

        assertSynced(mote, 1, withTime)
        assertSynced(mote, 2, v1Pcm)
        assertSynced(mote, 3, sameBoot)
        assertSynced(mote, 4, earlierBoot)
        assertEquals(MoteCodec.OPUS, stored(1).codec)
        assertEquals(MoteCodec.PCM16, stored(2).codec)
        assertEquals(1_765_500_000_000, stored(1).meta.startMs)
        assertFalse(stored(1).meta.startApproximate)
        assertTrue(stored(2).meta.startApproximate)
        assertFalse(stored(3).meta.startApproximate)
        assertTrue(stored(3).meta.startMs!! in before - 60_000..after - 60_000)
        assertTrue(stored(4).meta.startApproximate)
        assertTrue(mote.wallTimeMs!! in before..after)
        assertEquals(listOf(MoteOp.SET_TIME, MoteOp.GET_INFO, MoteOp.LIST), mote.ops().take(3))
    }

    @Test
    fun listsInPagesOfThreeAtMtu185() = runTest {
        println("DIAG test listsInPagesOfThreeAtMtu185")
        val mote = FakeMote(mtu = 185)
        for (id in 1L..7L) mote.addMemo(id, FakeMote.memo(MoteCodec.OPUS, frames = 10, seed = id.toInt()))
        assertEquals(MoteSyncState.Finished(NAME, 7), harness(mote).pass())
        // the second round's LIST comes back empty
        assertEquals(listOf(0L, 3L, 6L, 0L), mote.listAfterIds())
        assertEquals(7, store.memos.value.size)
    }

    @Test
    fun listsInPagesOfFourAtMtu247() = runTest {
        println("DIAG test listsInPagesOfFourAtMtu247")
        val mote = FakeMote(mtu = 247)
        for (id in 1L..7L) mote.addMemo(id, FakeMote.memo(MoteCodec.OPUS, frames = 10, seed = id.toInt()))
        assertEquals(MoteSyncState.Finished(NAME, 7), harness(mote).pass())
        assertEquals(listOf(0L, 4L, 0L), mote.listAfterIds())
        assertEquals(7, store.memos.value.size)
    }

    @Test
    fun resumesFetchFromTheLastGoodOffsetAfterAGap() = runTest {
        println("DIAG test resumesFetchFromTheLastGoodOffsetAfterAGap")
        val mote = FakeMote(mtu = 185)
        val file = FakeMote.memo(MoteCodec.PCM16, frames = 50, seed = 5)
        mote.addMemo(1, file)
        val gapAt = 40L * 178
        mote.dropDataAt += gapAt
        assertEquals(MoteSyncState.Finished(NAME, 1), harness(mote).pass())
        assertEquals(listOf(0L, gapAt), mote.fetchOffsets(1))
        assertTrue(FakeMote.Response(MoteOp.ABORT, MoteStatusCode.OK.code) in mote.responses)
        assertSynced(mote, 1, file)
    }

    @Test
    fun abortAfterTheDeviceFinishedGetsNoTransferAndResumes() = runTest {
        println("DIAG test abortAfterTheDeviceFinishedGetsNoTransferAndResumes")
        val mote = FakeMote(mtu = 247)
        val file = FakeMote.memo(MoteCodec.OPUS, frames = 30, seed = 6)
        mote.addMemo(1, file)
        // lose the second-to-last packet: the gap shows only after the device has sent the whole file
        val packets = (file.size + 239) / 240
        val gapAt = (packets - 2) * 240L
        mote.dropDataAt += gapAt
        assertEquals(MoteSyncState.Finished(NAME, 1), harness(mote).pass())
        assertTrue(FakeMote.Response(MoteOp.ABORT, MoteStatusCode.NO_TRANSFER.code) in mote.responses)
        assertEquals(listOf(0L, gapAt), mote.fetchOffsets(1))
        assertSynced(mote, 1, file)
    }

    /** Ends the fake's recording [after] it started (it starts mid-FETCH via `recordAfterPackets`). */
    private fun TestScope.endRecordingAfter(mote: FakeMote, after: Duration) {
        backgroundScope.launch {
            while (!mote.recording) delay(100.milliseconds)
            delay(after)
            mote.recording = false
        }
    }

    @Test
    fun recordingMidFetchResumesFromTheLastGoodOffsetOnceItEnds() = runTest {
        println("DIAG test recordingMidFetchResumesFromTheLastGoodOffsetOnceItEnds")
        val mote = FakeMote(mtu = 247)
        val first = FakeMote.memo(MoteCodec.PCM16, frames = 50, seed = 7)
        val second = FakeMote.memo(MoteCodec.OPUS, seed = 8)
        mote.addMemo(1, first)
        mote.addMemo(2, second)
        mote.recordAfterPackets = 10
        endRecordingAfter(mote, 20.seconds)

        assertEquals(MoteSyncState.Finished(NAME, 2), harness(mote).pass())
        assertTrue(FakeMote.Response(MoteOp.FETCH, MoteStatusCode.ABORTED_BY_RECORDING.code) in mote.responses)
        assertEquals(listOf(0L, 10L * 240), mote.fetchOffsets(1))
        assertSynced(mote, 1, first)
        assertSynced(mote, 2, second)
    }

    @Test
    fun recordingEndIsFoundByReadingStatusWhenNoNotificationArrives() = runTest {
        println("DIAG test recordingEndIsFoundByReadingStatusWhenNoNotificationArrives")
        val mote = FakeMote(mtu = 247)
        val file = FakeMote.memo(MoteCodec.PCM16, frames = 50, seed = 14)
        mote.addMemo(1, file)
        mote.notifyStatus = false
        mote.recordAfterPackets = 10
        endRecordingAfter(mote, 12.seconds)

        assertEquals(MoteSyncState.Finished(NAME, 1), harness(mote).pass())
        assertEquals(listOf(0L, 10L * 240), mote.fetchOffsets(1))
        assertSynced(mote, 1, file)
    }

    @Test
    fun recordingLongerThanTheWaitKeepsTheMemoForTheNextPass() = runTest {
        println("DIAG test recordingLongerThanTheWaitKeepsTheMemoForTheNextPass")
        val mote = FakeMote()
        val first = FakeMote.memo(MoteCodec.PCM16, frames = 50, seed = 7)
        val second = FakeMote.memo(MoteCodec.OPUS, seed = 8)
        mote.addMemo(1, first)
        mote.addMemo(2, second)
        mote.recordAfterPackets = 10
        val h = harness(mote)

        assertEquals(MoteSyncState.Finished(NAME, 0), h.pass())
        assertTrue(FakeMote.Response(MoteOp.FETCH, MoteStatusCode.ABORTED_BY_RECORDING.code) in mote.responses)
        assertFalse(MoteOp.DELETE in mote.ops())
        assertTrue(mote.hasMemo(1) && mote.hasMemo(2))
        assertTrue(store.memos.value.isEmpty())

        mote.recording = false
        assertEquals(MoteSyncState.Finished(NAME, 2), h.pass())
        assertSynced(mote, 1, first)
        assertSynced(mote, 2, second)
    }

    @Test
    fun busyWhileRecordingSkipsEveryMemo() = runTest {
        println("DIAG test busyWhileRecordingSkipsEveryMemo")
        val mote = FakeMote()
        mote.addMemo(1, FakeMote.memo(MoteCodec.OPUS, seed = 9))
        mote.recording = true
        assertEquals(MoteSyncState.Finished(NAME, 0), harness(mote).pass())
        assertTrue(mote.hasMemo(1))
        assertFalse(MoteOp.DELETE in mote.ops())
        assertTrue(store.memos.value.isEmpty())
    }

    @Test
    fun crcMismatchFailsWithoutDeleting() = runTest {
        println("DIAG test crcMismatchFailsWithoutDeleting")
        val mote = FakeMote()
        mote.addMemo(1, FakeMote.memo(MoteCodec.OPUS, seed = 10))
        mote.corruptCrc = true
        val end = harness(mote).pass()
        assertIs<MoteSyncState.Failed>(end)
        assertTrue("CRC" in end.message)
        assertTrue(mote.hasMemo(1))
        assertFalse(MoteOp.DELETE in mote.ops())
        assertTrue(store.memos.value.isEmpty())
    }

    @Test
    fun deleteNotFoundCountsAsDeleted() = runTest {
        println("DIAG test deleteNotFoundCountsAsDeleted")
        val mote = FakeMote()
        val file = FakeMote.memo(MoteCodec.OPUS, seed = 11)
        mote.addMemo(1, file)
        mote.onFetchDone = { mote.removeMemo(it) }
        assertEquals(MoteSyncState.Finished(NAME, 1), harness(mote).pass())
        assertTrue(FakeMote.Response(MoteOp.DELETE, MoteStatusCode.NOT_FOUND.code) in mote.responses)
        assertSynced(mote, 1, file)
    }

    @Test
    fun deviceVanishingMidTransferFailsAndTheNextPassSyncsTheMemo() = runTest {
        println("DIAG test deviceVanishingMidTransferFailsAndTheNextPassSyncsTheMemo")
        val mote = FakeMote()
        val file = FakeMote.memo(MoteCodec.PCM16, frames = 50, seed = 12)
        mote.addMemo(1, file)
        mote.vanishAfterPackets = 20
        val h = harness(mote)

        assertIs<MoteSyncState.Failed>(h.pass())
        assertTrue(mote.hasMemo(1))
        assertTrue(store.memos.value.isEmpty())

        assertEquals(MoteSyncState.Finished(NAME, 1), h.pass())
        assertSynced(mote, 1, file)
    }

    @Test
    fun lostCreditsAreToppedUpAndTheFetchCarriesOn() = runTest {
        println("DIAG test lostCreditsAreToppedUpAndTheFetchCarriesOn")
        val mote = FakeMote()
        val file = FakeMote.memo(MoteCodec.PCM16, frames = 50, seed = 13)
        mote.addMemo(1, file)
        // both CREDIT batches are lost: the device spends its first 32 credits and waits for more
        mote.creditsToLose = 2
        assertEquals(MoteSyncState.Finished(NAME, 1), harness(mote).pass())
        assertEquals(listOf(0L), mote.fetchOffsets(1))
        assertSynced(mote, 1, file)
    }

    @Test
    fun aStallThatCreditsDoNotFixIsAbortedAndResumedInTheSamePass() = runTest {
        println("DIAG test aStallThatCreditsDoNotFixIsAbortedAndResumedInTheSamePass")
        val mote = FakeMote(mtu = 247)
        val file = FakeMote.memo(MoteCodec.PCM16, frames = 50, seed = 13)
        mote.addMemo(1, file)
        // the top-up is lost as well
        mote.creditsToLose = 3
        assertEquals(MoteSyncState.Finished(NAME, 1), harness(mote).pass())
        assertTrue(FakeMote.Response(MoteOp.ABORT, MoteStatusCode.OK.code) in mote.responses)
        assertEquals(listOf(0L, 32L * 240), mote.fetchOffsets(1))
        assertSynced(mote, 1, file)
    }

    private companion object {
        const val NAME = "Mote-TEST"
    }
}
