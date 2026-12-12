package coredevices.libmote.sync

import com.juul.kable.Peripheral

// Android keeps scanning in the background (the scan restarts on a timer, which Android runs), so no pending connection.
internal actual fun moteKnownPeripheral(identifier: String): Peripheral? = null
