package com.carlosrpg.whatsappauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The emulator has no Bluetooth. Debug builds take the connected devices from adb ("none" = none of them):
 * adb shell am broadcast --user 10 -n com.carlosrpg.whatsappauto/.DebugReceiver --es devices AA:BB:CC:DD:EE:01=Ana,AA:BB:CC:DD:EE:02=Rui
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val bluetooth = context.app.bluetooth
        intent.getStringExtra("devices")?.let { list ->
            bluetooth.fake = list.split(',').filter { '=' in it }.map { PairedDevice(it.substringBefore('='), it.substringAfter('=')) }
        }
        bluetooth.refresh()
        // Ages every sign-in, so the next check refreshes it.
        if (intent.hasExtra("age")) context.app.accounts.list.value.forEach { a -> context.app.accounts.update(a.id) { it.copy(lastAlive = 1) } }
    }
}
