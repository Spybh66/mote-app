package coredevices.libmote.store

import coredevices.libmote.protocol.MoteCodec
import coredevices.libmote.sync.FakeMote
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A memo saved but not deleted on the device is fetched and saved again by the next sync. */
class MoteMemoRedeliveryTest {
    private val dir = Path(SystemTemporaryDirectory, "mote-redelivery-test-${Random.nextLong().toULong()}")
    private val store = MoteMemoStore(dir)

    @AfterTest
    fun cleanUp() {
        if (!SystemFileSystem.exists(dir)) return
        SystemFileSystem.list(dir).forEach { SystemFileSystem.delete(it) }
        SystemFileSystem.delete(dir)
    }

    private fun meta(syncedAt: Long, start: Long?) = StoredMemoMeta("Mote-TEST", 1, syncedAt, start, start == null)

    @Test
    fun aRedeliveredMemoStaysIngestedAndKeepsItsDates() = runTest {
        val file = FakeMote.memo(MoteCodec.OPUS, seed = 21)
        val first = store.save(file, meta(syncedAt = 1_000, start = 500))
        store.markIngested(first)

        val again = store.save(file, meta(syncedAt = 9_000, start = 8_000))
        assertEquals(1, store.memos.value.size)
        assertTrue(again.meta.ingested)
        assertEquals(1_000, again.meta.syncedAtMs)
        assertEquals(500, again.meta.startMs)
    }

    @Test
    fun aRedeliveredMemoNotYetIngestedStaysPending() = runTest {
        val file = FakeMote.memo(MoteCodec.PCM16, seed = 22)
        store.save(file, meta(syncedAt = 1_000, start = null))
        val again = store.save(file, meta(syncedAt = 9_000, start = null))
        assertEquals(1, store.memos.value.size)
        assertFalse(again.meta.ingested)
    }

    @Test
    fun aDifferentMemoIsSavedSeparately() = runTest {
        store.markIngested(store.save(FakeMote.memo(MoteCodec.OPUS, seed = 23), meta(1_000, 500)))
        val other = store.save(
            FakeMote.memo(MoteCodec.OPUS, seed = 24),
            StoredMemoMeta("Mote-TEST", 2, 2_000, 1_500, false),
        )
        assertEquals(2, store.memos.value.size)
        assertFalse(other.meta.ingested)
    }
}
