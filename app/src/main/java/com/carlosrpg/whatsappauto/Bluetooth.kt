package com.carlosrpg.whatsappauto

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PairedDevice(val address: String, val name: String)

/** The paired devices connected to the car right now: who is in it. */
class Bluetooth(private val context: Context) {
    private val _connected = MutableStateFlow<List<PairedDevice>>(emptyList())
    val connected: StateFlow<List<PairedDevice>> = _connected.asStateFlow()

    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
            // A drop locks at once, even if the adapter still lists the device for a moment.
            if (intent.action != BluetoothDevice.ACTION_ACL_DISCONNECTED) return
            val gone = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.address ?: return
            _connected.value = _connected.value.filter { it.address != gone }
            // A phone can hold two links to the car (the low energy one comes and goes): one ending says nothing of the
            // other, so a look in a moment, not at the next check a minute away.
            main.postDelayed(::refresh, RECHECK_MS)
        }
    }

    fun start() {
        context.registerReceiver(changes, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        })
        refresh()
    }

    /** Also called on a timer: a broadcast can be missed while the car sleeps. */
    // shortcut: a link counts as the person, so a device faking the phone's address could unlock for the moment it
    // takes the car to refuse it; ask for a connected audio profile as well if the car's stack reports one.
    @SuppressLint("MissingPermission") // BLUETOOTH, granted at install on Android 11, the car's version
    fun refresh() {
        _connected.value = fake ?: runCatching {
            BluetoothAdapter.getDefaultAdapter()?.takeIf { it.isEnabled }?.bondedDevices.orEmpty().filter(::isConnected)
                .map { PairedDevice(it.address, it.name?.takeIf(String::isNotBlank) ?: it.address) }.sortedBy { it.name.lowercase() }
        }.getOrDefault(emptyList())
    }

    /** `BluetoothDevice.isConnected()`: hidden on Android 11, read by reflection (as QuickSettings does on this car). */
    private fun isConnected(device: BluetoothDevice) =
        runCatching { BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean }.getOrDefault(false)

    /** Debug builds only (DebugReceiver): devices to pretend are connected, for an emulator without Bluetooth. */
    internal var fake: List<PairedDevice>? = null

    private val main = Handler(Looper.getMainLooper())

    private companion object {
        const val RECHECK_MS = 3_000L
    }
}
