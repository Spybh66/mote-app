package coredevices.libmote.sync

import com.juul.kable.DiscoveredCharacteristic
import com.juul.kable.Peripheral
import com.juul.kable.WriteType
import coredevices.libmote.protocol.MoteProtocolException
import coredevices.libmote.protocol.MoteUuids
import kotlinx.coroutines.flow.Flow
import kotlin.uuid.Uuid

/** A connected Mote's sync service (`docs/mote/gatt.md` §3), as [MoteSync] uses it. */
internal interface MoteLink {
    /** Control Point indications; [onSubscribed] runs once they are enabled. */
    fun controlPointIndications(onSubscribed: suspend () -> Unit): Flow<ByteArray>

    /** Data notifications; [onSubscribed] runs once they are enabled. */
    fun dataNotifications(onSubscribed: suspend () -> Unit): Flow<ByteArray>

    suspend fun writeControlPoint(bytes: ByteArray, withResponse: Boolean)

    suspend fun readStatus(): ByteArray

    /** Status notifications (`docs/mote/gatt.md` §6), e.g. when a recording ends. */
    fun statusNotifications(): Flow<ByteArray>
}

internal class KableMoteLink(private val p: Peripheral) : MoteLink {
    private val cp = characteristic(MoteUuids.CONTROL_POINT)
    private val data = characteristic(MoteUuids.DATA)
    private val status = characteristic(MoteUuids.STATUS)

    private fun characteristic(uuid: Uuid): DiscoveredCharacteristic =
        p.services.value?.firstOrNull { it.serviceUuid == MoteUuids.SERVICE }
            ?.characteristics?.firstOrNull { it.characteristicUuid == uuid }
            ?: throw MoteProtocolException("device has no characteristic $uuid")

    override fun controlPointIndications(onSubscribed: suspend () -> Unit): Flow<ByteArray> =
        p.observe(cp) { onSubscribed() }

    override fun dataNotifications(onSubscribed: suspend () -> Unit): Flow<ByteArray> =
        p.observe(data) { onSubscribed() }

    override suspend fun writeControlPoint(bytes: ByteArray, withResponse: Boolean) {
        p.write(cp, bytes, if (withResponse) WriteType.WithResponse else WriteType.WithoutResponse)
    }

    override suspend fun readStatus(): ByteArray = p.read(status)

    override fun statusNotifications(): Flow<ByteArray> = p.observe(status)
}
