package com.carlosrpg.whatsappauto

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var accounts: Accounts private set
    lateinit var access: Access private set
    lateinit var bluetooth: Bluetooth private set
    lateinit var notifier: Notifier private set
    lateinit var sound: Sound private set
    lateinit var faces: Faces private set
    lateinit var hub: Hub private set
    lateinit var storage: Storage private set

    override fun onCreate() {
        super.onCreate()
        // Gecko's own processes run this class too.
        if (getProcessName() != packageName) return
        accounts = Accounts(this)
        access = Access(this)
        bluetooth = Bluetooth(this)
        notifier = Notifier(this)
        sound = Sound(this)
        faces = Faces(this)
        hub = Hub(this)
        storage = Storage(this)
        bluetooth.start()
        hub.start()
        // Always on: whatever brought the process up (boot, the app opened, QuickSettings asking) starts the service.
        MessageService.start(this)
    }
}

val Context.app: App get() = applicationContext as App
