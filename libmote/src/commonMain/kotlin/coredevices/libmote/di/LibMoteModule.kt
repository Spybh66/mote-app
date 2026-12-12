package coredevices.libmote.di

import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.sync.MoteAutoSync
import coredevices.libmote.sync.MoteSync
import org.koin.dsl.module

val libMoteModule = module {
    single { MoteMemoStore() }
    single { MoteSync(get()) }
    single { MoteAutoSync(get(), get(), get()) }
}
