package coredevices.libmote.store

import co.touchlab.kermit.Logger
import coredevices.libmote.protocol.MemoAudio
import coredevices.libmote.protocol.MemoHeader
import coredevices.libmote.protocol.MoteCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal expect fun moteDataDirectory(): Path

@Serializable
data class StoredMemoMeta(
    val device: String,
    val memoId: Long,
    val syncedAtMs: Long,
    /** Wall time the recording started, or null when it can't be known. */
    val startMs: Long?,
    /** True when [startMs] is an estimate (sync time) rather than device time. */
    val startApproximate: Boolean,
    /** True once the memo was handed to the app's recording pipeline (transcription). */
    val ingested: Boolean = false,
    /** Set when the `.mt` was deleted to save space; the memo stays listed from this sidecar. */
    val removedAudio: RemovedAudio? = null,
)

@Serializable
data class RemovedAudio(val codec: MoteCodec, val durationMs: Long)

/** A re-delivered memo keeps what is already known about it, so it is not transcribed twice. */
internal fun StoredMemoMeta.keepingStateOf(old: StoredMemoMeta): StoredMemoMeta =
    copy(ingested = old.ingested, syncedAtMs = old.syncedAtMs, startMs = old.startMs, startApproximate = old.startApproximate)

data class StoredMemo(
    val name: String,
    val file: Path,
    val meta: StoredMemoMeta,
    val codec: MoteCodec,
    val duration: Duration,
    val sizeBytes: Long,
) {
    val start: Instant? get() = meta.startMs?.let { Instant.fromEpochMilliseconds(it) }

    /** False once [MoteMemoStore.removeAudio] deleted the `.mt`; [file] no longer exists then. */
    val hasAudio: Boolean get() = meta.removedAudio == null
}

/** Synced memo files (`.mt`, exactly as on the device) with a small JSON sidecar each. */
class MoteMemoStore(private val dir: Path = Path(moteDataDirectory(), "mote")) {
    private val logger = Logger.withTag("MoteMemoStore")
    private val json = Json { ignoreUnknownKeys = true }
    private val _memos = MutableStateFlow<List<StoredMemo>>(emptyList())
    val memos: StateFlow<List<StoredMemo>> = _memos.asStateFlow()

    suspend fun save(file: ByteArray, meta: StoredMemoMeta): StoredMemo = withContext(Dispatchers.IO) {
        val header = MemoHeader.parse(file)
        SystemFileSystem.createDirectories(dir)
        val name = "${meta.device.filter { it.isLetterOrDigit() }}-m${meta.memoId.toString().padStart(5, '0')}-b${header.bootCount}-u${header.startUptimeMs}"
        val tmp = Path(dir, "$name.mt.tmp")
        SystemFileSystem.sink(tmp).buffered().use { it.write(file) }
        SystemFileSystem.atomicMove(tmp, Path(dir, "$name.mt"))
        writeMeta(name, existingMeta(name)?.let { old -> meta.keepingStateOf(old) } ?: meta)
        refreshBlocking()
        _memos.value.first { it.name == name }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) { refreshBlocking() }

    suspend fun read(memo: StoredMemo): ByteArray = withContext(Dispatchers.IO) { readBytes(memo.file) }

    /** Records that [memo] was handed on, so it is not ingested twice. */
    suspend fun markIngested(memo: StoredMemo) = withContext(Dispatchers.IO) {
        writeMeta(memo.name, memo.meta.copy(ingested = true))
        refreshBlocking()
    }

    /**
     * The sidecar of a memo saved before, if any. The same memo comes again when a sync saved it but could not DELETE it
     * on the device (link lost, device busy): the name is the same (device, memo id, boot, uptime), and its sidecar can
     * outlive its audio (memo cleanup), so look for the `.json`.
     */
    private fun existingMeta(name: String): StoredMemoMeta? {
        val p = Path(dir, "$name.json")
        if (!SystemFileSystem.exists(p)) return null
        return try {
            json.decodeFromString(StoredMemoMeta.serializer(), readBytes(p).decodeToString())
        } catch (e: Exception) {
            logger.w(e) { "unreadable sidecar $p, replacing it" }
            null
        }
    }

    private fun writeMeta(name: String, meta: StoredMemoMeta) {
        val tmp = Path(dir, "$name.json.tmp")
        SystemFileSystem.sink(tmp).buffered().use {
            it.write(json.encodeToString(StoredMemoMeta.serializer(), meta).encodeToByteArray())
        }
        SystemFileSystem.atomicMove(tmp, Path(dir, "$name.json"))
    }

    /** Deletes the memo's `.mt` but keeps it listed, for when its audio lives on elsewhere. */
    suspend fun removeAudio(memo: StoredMemo) = withContext(Dispatchers.IO) {
        writeMeta(memo.name, memo.meta.copy(removedAudio = RemovedAudio(memo.codec, memo.duration.inWholeMilliseconds)))
        SystemFileSystem.delete(memo.file, mustExist = false)
        refreshBlocking()
    }

    suspend fun delete(memo: StoredMemo) = withContext(Dispatchers.IO) {
        SystemFileSystem.delete(memo.file, mustExist = false)
        SystemFileSystem.delete(Path(dir, "${memo.name}.json"), mustExist = false)
        refreshBlocking()
    }

    private fun readBytes(p: Path): ByteArray = SystemFileSystem.source(p).buffered().use { it.readByteArray() }

    private fun refreshBlocking() {
        if (!SystemFileSystem.exists(dir)) {
            _memos.value = emptyList()
            return
        }
        _memos.value = SystemFileSystem.list(dir)
            .filter { it.name.endsWith(".json") }
            .mapNotNull { metaPath ->
                try {
                    val name = metaPath.name.removeSuffix(".json")
                    val meta = json.decodeFromString(StoredMemoMeta.serializer(), readBytes(metaPath).decodeToString())
                    val file = Path(dir, "$name.mt")
                    val removed = meta.removedAudio
                    if (!SystemFileSystem.exists(file) && removed != null) {
                        return@mapNotNull StoredMemo(name, file, meta, removed.codec, removed.durationMs.milliseconds, 0)
                    }
                    val bytes = readBytes(file)
                    val header = MemoHeader.parse(bytes)
                    StoredMemo(
                        name = name,
                        file = file,
                        meta = meta.copy(removedAudio = null),
                        codec = header.codec,
                        duration = MemoAudio.duration(MemoAudio.sampleCount(bytes, header), header.rate),
                        sizeBytes = bytes.size.toLong(),
                    )
                } catch (e: Exception) {
                    logger.w(e) { "skipping unreadable memo $metaPath" }
                    null
                }
            }
            .sortedByDescending { it.meta.startMs ?: it.meta.syncedAtMs }
    }
}
