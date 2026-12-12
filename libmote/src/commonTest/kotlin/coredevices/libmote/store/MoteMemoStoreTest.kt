package coredevices.libmote.store

import coredevices.libmote.protocol.MemoHeader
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
import kotlin.time.Duration.Companion.seconds

class MoteMemoStoreTest {
    private val dir = Path(SystemTemporaryDirectory, "mote-store-test-${Random.nextLong().toULong()}")

    @AfterTest
    fun cleanUp() {
        if (!SystemFileSystem.exists(dir)) return
        SystemFileSystem.list(dir).forEach { SystemFileSystem.delete(it) }
        SystemFileSystem.delete(dir)
    }

    private fun le32(v: Long) = ByteArray(4) { (v ushr (8 * it)).toByte() }
    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())

    /** v2 PCM16 memo at 16 kHz, [samples] long. */
    private fun pcmMemo(samples: Int): ByteArray =
        le32(MemoHeader.MAGIC) + byteArrayOf(2, 0) + le16(40) +
            le32(16000) + le32(samples.toLong()) + le32(0) + le32(0) + le32(0) + le32(0) + le32(0) + le32(1) +
            ByteArray(samples * 2)

    private val meta = StoredMemoMeta("Mote", memoId = 7, syncedAtMs = 1_000, startMs = 500, startApproximate = false)

    @Test
    fun removeAudioKeepsMemoListed() = runTest {
        val store = MoteMemoStore(dir)
        val saved = store.save(pcmMemo(16000), meta)
        assertTrue(saved.hasAudio)

        store.removeAudio(saved)

        assertFalse(SystemFileSystem.exists(saved.file))
        val memo = store.memos.value.single()
        assertFalse(memo.hasAudio)
        assertEquals(saved.name, memo.name)
        assertEquals(saved.codec, memo.codec)
        assertEquals(1.seconds, memo.duration)

        val reloaded = MoteMemoStore(dir).apply { refresh() }.memos.value.single()
        assertFalse(reloaded.hasAudio)
        assertEquals(1.seconds, reloaded.duration)
    }

    @Test
    fun deleteRemovesMemoWithOrWithoutAudio() = runTest {
        val store = MoteMemoStore(dir)
        val first = store.save(pcmMemo(100), meta)
        val second = store.save(pcmMemo(100), meta.copy(memoId = 8))
        store.removeAudio(second)

        store.delete(first)
        store.delete(store.memos.value.single())

        assertTrue(store.memos.value.isEmpty())
        assertTrue(SystemFileSystem.list(dir).isEmpty())
    }
}
