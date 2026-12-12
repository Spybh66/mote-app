package coredevices.libmote.sync

import co.touchlab.kermit.Logger
import com.juul.kable.CentralManager
import com.russhwolf.settings.Settings

/**
 * Opts Kable's shared CoreBluetooth central into state preservation and restoration while Mote auto-sync is on and a
 * Mote is paired. iOS then keeps the scan for the Mote service alive after it kills the app in the background, and
 * relaunches the app when the Mote advertises, so auto-sync carries on. (A user who force-quits the app stops this
 * until they open it again; iOS never relaunches a force-quit app.)
 *
 * Call before anything touches Bluetooth: Kable's central can be configured only before it is created. It is shared
 * with the Pebble watch code, which turns the same option on from its own setting; either one turning it on is enough.
 * A change to pairing or the auto-sync switch takes effect at the next launch.
 */
fun configureMoteBleRestoration(settings: Settings): Boolean {
    if (!MotePairing.isPairedIn(settings) || !MoteAutoSync.isEnabledIn(settings)) return false
    return try {
        CentralManager.configure { stateRestoration = true }
        Logger.withTag("MoteBleRestoration").i { "CoreBluetooth state restoration on for Mote auto-sync" }
        true
    } catch (e: IllegalStateException) {
        Logger.withTag("MoteBleRestoration").w(e) { "Kable central already created; state restoration not enabled" }
        false
    }
}
