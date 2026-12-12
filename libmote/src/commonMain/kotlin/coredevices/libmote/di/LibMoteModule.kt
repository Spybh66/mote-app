package coredevices.libmote.di

import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.MoteStoragePreferences
import coredevices.libmote.sync.MoteAutoSync
import coredevices.libmote.sync.MoteBackgroundRunner
import coredevices.libmote.sync.MoteDeviceStatusStore
import coredevices.libmote.sync.MotePairing
import coredevices.libmote.sync.MoteSync
import org.koin.dsl.module

val libMoteModule = module {
    single { MoteMemoStore() }
    single { MoteStoragePreferences(get()) }
    single { MoteDeviceStatusStore(get()) }
    single { MotePairing(get()) }
    single { MoteSync(get(), get(), get()) }
    single { MoteAutoSync(get(), get(), getOrNull<MoteBackgroundRunner>() ?: MoteBackgroundRunner.Direct, get()) }
}
