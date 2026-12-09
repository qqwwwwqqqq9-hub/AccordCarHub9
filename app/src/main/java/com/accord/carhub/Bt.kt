package com.accord.carhub

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper

object Bt {
    private val PROFILES = listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)

    fun adapter(ctx: Context): BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun hasPerm(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun nameOf(d: BluetoothDevice): String = try { d.name ?: d.address } catch (e: Exception) { d.address }

    @SuppressLint("MissingPermission")
    fun bonded(ctx: Context): List<BluetoothDevice> {
        if (!hasPerm(ctx)) return emptyList()
        return try { adapter(ctx)?.bondedDevices?.toList() ?: emptyList() } catch (e: Exception) { emptyList() }
    }

    @SuppressLint("MissingPermission")
    private fun withProxy(ctx: Context, profile: Int, block: (BluetoothProfile) -> Unit) {
        val ad = adapter(ctx) ?: return
        try {
            ad.getProfileProxy(ctx.applicationContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                    try { block(proxy) } catch (_: Exception) { }
                    try { ad.closeProfileProxy(p, proxy) } catch (_: Exception) { }
                }
                override fun onServiceDisconnected(p: Int) {}
            }, profile)
        } catch (_: Exception) { }
    }

    private fun publish(d: BluetoothDevice?) {
        Store.btConnectedName = d?.let { nameOf(it) }
        Store.btConnectedAddr = d?.address
    }

    @SuppressLint("MissingPermission")
    fun refresh(ctx: Context, done: () -> Unit = {}) {
        val ad = adapter(ctx)
        if (ad == null || !hasPerm(ctx) || !ad.isEnabled) {
            publish(null)
            done()
            return
        }
        val obd = Prefs(ctx).obdAddr
        withProxy(ctx, BluetoothProfile.A2DP) { proxy ->
            val d = proxy.connectedDevices.firstOrNull { it.address != obd }
            if (d != null) {
                publish(d)
                done()
            } else {
                withProxy(ctx, BluetoothProfile.HEADSET) { hp ->
                    publish(hp.connectedDevices.firstOrNull { it.address != obd })
                    done()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(ctx: Context, dev: BluetoothDevice) {
        val ad = adapter(ctx) ?: return
        if (dev.address == Prefs(ctx).obdAddr) return
        if (!ad.isEnabled) { try { @Suppress("DEPRECATION") ad.enable() } catch (_: Exception) { } }
        for (p in PROFILES) {
            withProxy(ctx, p) { proxy ->
                try {
                    if (proxy.connectedDevices.none { it.address == dev.address }) {
                        proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, dev)
                    }
                } catch (_: Exception) { }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect(ctx: Context) {
        Store.manualDisconnect = true
        val obd = Prefs(ctx).obdAddr
        for (p in PROFILES) {
            withProxy(ctx, p) { proxy ->
                for (d in proxy.connectedDevices) {
                    if (d.address == obd) continue
                    try {
                        proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(proxy, d)
                    } catch (_: Exception) { }
                }
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({ refresh(ctx) }, 1500)
    }
}

object AutoConnect {
    private val handler = Handler(Looper.getMainLooper())
    private var tries = 0
    @Volatile private var active = false
    @Volatile private var startedAt = 0L
    @Volatile private var lastEnd = 0L

    private fun finish() {
        Store.btBusy = false
        active = false
        lastEnd = System.currentTimeMillis()
    }

    fun run(ctx: Context) {
        val p = Prefs(ctx)
        if (!p.autoConnect || p.deviceAddr.isEmpty() || !Bt.hasPerm(ctx)) return
        val now = System.currentTimeMillis()
        if (active && now - startedAt > 120000) active = false
        if (active || now - lastEnd < 15000) return
        Store.manualDisconnect = false
        tries = 0
        active = true
        startedAt = now
        handler.removeCallbacksAndMessages(null)
        handler.post(object : Runnable {
            override fun run() {
                val dev = Bt.bonded(ctx).firstOrNull { it.address == p.deviceAddr }
                if (dev == null || Store.manualDisconnect || dev.address == p.obdAddr) {
                    finish()
                    return
                }
                Bt.refresh(ctx) {
                    if (Store.btConnectedAddr == dev.address || tries >= 5) {
                        finish()
                    } else {
                        tries++
                        Store.btBusy = true
                        Bt.connect(ctx, dev)
                        handler.postDelayed(this, 8000L + tries * 4000L)
                    }
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectAudio(ctx: Context, dev: BluetoothDevice) {
        if (!hasPerm(ctx) || dev.address == Prefs(ctx).obdAddr) return
        val ad = adapter(ctx) ?: return
        if (!ad.isEnabled) return
        withProxy(ctx, BluetoothProfile.A2DP) { proxy ->
            try {
                if (proxy.connectedDevices.none { it.address == dev.address })
                    proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, dev)
            } catch (_: Exception) { }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnectAudio(ctx: Context, address: String) {
        if (address.isBlank() || !hasPerm(ctx)) return
        withProxy(ctx, BluetoothProfile.A2DP) { proxy ->
            proxy.connectedDevices.filter { it.address == address }.forEach { d ->
                try {
                    proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(proxy, d)
                } catch (_: Exception) { }
            }
        }
    }
}
