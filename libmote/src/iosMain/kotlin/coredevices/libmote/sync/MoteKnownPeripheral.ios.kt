package coredevices.libmote.sync

import co.touchlab.kermit.Logger
import com.juul.kable.Peripheral
import kotlin.uuid.Uuid

internal actual fun moteKnownPeripheral(identifier: String): Peripheral? = try {
    // CoreBluetooth's per-phone UUID for the Mote; the same Peripheral the pairing scan saw.
    Peripheral(Uuid.parse(identifier)) { forceCharacteristicEqualityByUuid = true }
} catch (e: NoSuchElementException) {
    Logger.withTag("MoteSync").w { "CoreBluetooth no longer knows $identifier; scanning instead" }
    null
} catch (e: IllegalArgumentException) {
    null
}
