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
import java.util.concurrent.ConcurrentHashMap

object Bt {
    private val PROFILES = listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)

    // 11 = A2DP_SINK ، 16 = HEADSET_CLIENT (مخفيان؛ يشتغلان فقط على الأجهزة اللي تدعمهما)
    private val ALL_PROFILES = listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET, 11, 16)
    private val snap = ConcurrentHashMap<Int, List<BluetoothDevice>>()
    @Volatile private var lastAll = 0L

    fun hasScanPerm(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 31)
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        else
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun adapter(ctx: Context): BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun hasPerm(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** اسم بلوتوث الجهاز نفسه */
    @SuppressLint("MissingPermission")
    fun selfName(ctx: Context): String = try { adapter(ctx)?.name ?: "" } catch (e: Exception) { "" }

    @SuppressLint("MissingPermission")
    fun setSelfName(ctx: Context, n: String): Boolean = try { adapter(ctx)?.setName(n) ?: false } catch (e: Exception) { false }

    @SuppressLint("MissingPermission")
    fun isDiscoverable(ctx: Context): Boolean = try {
        val m = adapter(ctx)?.scanMode
        m == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
    } catch (e: Exception) { false }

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

    /** يحدّث اسم الجهاز المتصل حالياً (صوت الوسائط) */
    @SuppressLint("MissingPermission")
    fun refresh(ctx: Context, done: () -> Unit = {}) {
        val ad = adapter(ctx)
        if (ad == null || !hasPerm(ctx) || !ad.isEnabled) {
            Store.btConnectedName = null
            Store.btConnectedAddr = null
            done()
            return
        }
        withProxy(ctx, BluetoothProfile.A2DP) { proxy ->
            val d = proxy.connectedDevices.firstOrNull()
            Store.btConnectedName = d?.let { nameOf(it) }
            Store.btConnectedAddr = d?.address
            done()
        }
    }

    /** اتصال بالجهاز عبر الصوت (A2DP) والمكالمات (HFP) */
    @SuppressLint("MissingPermission")
    fun connect(ctx: Context, dev: BluetoothDevice) {
        val ad = adapter(ctx) ?: return
        if (!ad.isEnabled) { try { @Suppress("DEPRECATION") ad.enable() } catch (_: Exception) { } }
        for (p in PROFILES) {
            withProxy(ctx, p) { proxy ->
                try {
                    proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, dev)
                } catch (_: Exception) { }
            }
        }
    }

    /** يحدّث قائمة كل الأجهزة المتصلة (أكثر من جهاز بنفس الوقت) */
    @SuppressLint("MissingPermission")
    fun refreshAll(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastAll < 1500) return
        lastAll = now
        val ad = adapter(ctx)
        if (ad == null || !hasPerm(ctx) || !ad.isEnabled) {
            snap.clear()
            Store.btConn = emptyMap()
            return
        }
        for (p in ALL_PROFILES) {
            withProxy(ctx, p) { proxy ->
                snap[p] = proxy.connectedDevices.toList()
                val m = HashMap<String, String>()
                for (l in snap.values) for (d in l) m[d.address] = nameOf(d)
                Store.btConn = m
            }
        }
    }

    /** اتصال بجهاز واحد (الصوت + المكالمات) بدون المساس بباقي الأجهزة المتصلة */
    @SuppressLint("MissingPermission")
    fun connectDev(ctx: Context, dev: BluetoothDevice) {
        val ad = adapter(ctx) ?: return
        if (!ad.isEnabled) { try { @Suppress("DEPRECATION") ad.enable() } catch (_: Exception) { } }
        try { ad.cancelDiscovery() } catch (_: Exception) { }
        for (p in ALL_PROFILES) {
            withProxy(ctx, p) { proxy ->
                try {
                    proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, dev)
                } catch (_: Exception) { }
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({ lastAll = 0L; refreshAll(ctx) }, 2500)
    }

    /** فصل جهاز واحد فقط */
    @SuppressLint("MissingPermission")
    fun disconnectDev(ctx: Context, addr: String) {
        for (p in ALL_PROFILES) {
            withProxy(ctx, p) { proxy ->
                for (d in proxy.connectedDevices) {
                    if (d.address == addr) {
                        try {
                            proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(proxy, d)
                        } catch (_: Exception) { }
                    }
                }
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({ lastAll = 0L; refreshAll(ctx) }, 1800)
    }

    /** قطع الاتصال */
    @SuppressLint("MissingPermission")
    fun disconnect(ctx: Context) {
        Store.manualDisconnect = true
        for (p in PROFILES) {
            withProxy(ctx, p) { proxy ->
                for (d in proxy.connectedDevices) {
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

    /** يحاول يتصل بالجوال المحفوظ عدة مرات (لين يتصل) */
    fun run(ctx: Context) {
        val p = Prefs(ctx)
        if (!p.autoConnect || p.deviceAddr.isEmpty() || !Bt.hasPerm(ctx)) return
        Store.manualDisconnect = false
        tries = 0
        handler.removeCallbacksAndMessages(null)
        handler.post(object : Runnable {
            override fun run() {
                val dev = Bt.bonded(ctx).firstOrNull { it.address == p.deviceAddr }
                if (dev == null || Store.manualDisconnect) { Store.btBusy = false; return }
                Bt.refresh(ctx) {
                    if (Store.btConnectedName != null || tries >= 8) {
                        Store.btBusy = false
                    } else {
                        tries++
                        Store.btBusy = true
                        Bt.connect(ctx, dev)
                        handler.postDelayed(this, 6000)
                    }
                }
            }
        })
    }
}
