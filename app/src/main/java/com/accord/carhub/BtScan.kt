package com.accord.carhub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** بحث واقتران بالأجهزة من داخل التطبيق (بدون الخروج لإعدادات الجوال) */
object BtScan {
    private class Found(val addr: String, var name: String, var rssi: Int, var cls: Int)

    private val found = ConcurrentHashMap<String, Found>()
    @Volatile var scanning = false
    private var registered = false

    @Suppress("DEPRECATION")
    private fun devOf(i: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33)
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    private val rx = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(c: Context, i: Intent) {
            try {
                when (i.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val d = devOf(i)
                        if (d != null) {
                            val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                            val nm = try { d.name ?: "" } catch (_: Exception) { "" }
                            val cl = try { d.bluetoothClass?.deviceClass ?: -1 } catch (_: Exception) { -1 }
                            val old = found[d.address]
                            if (old == null) found[d.address] = Found(d.address, nm, rssi, cl)
                            else {
                                if (nm.isNotEmpty()) old.name = nm
                                if (rssi != Short.MIN_VALUE.toInt()) old.rssi = rssi
                                if (cl != -1) old.cls = cl
                            }
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_STARTED -> scanning = true
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> scanning = false
                    BluetoothDevice.ACTION_ACL_CONNECTED,
                    BluetoothDevice.ACTION_ACL_DISCONNECTED,
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> Bt.refreshAll(c)
                }
            } catch (_: Exception) { }
        }
    }

    private fun register(ctx: Context) {
        if (registered) return
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(ctx.applicationContext, rx, f, ContextCompat.RECEIVER_EXPORTED)
            registered = true
        } catch (_: Exception) { }
    }

    @SuppressLint("MissingPermission")
    fun start(ctx: Context): Boolean {
        if (!Bt.hasPerm(ctx) || !Bt.hasScanPerm(ctx)) return false
        val ad = Bt.adapter(ctx) ?: return false
        register(ctx)
        if (!ad.isEnabled) { try { @Suppress("DEPRECATION") ad.enable() } catch (_: Exception) { } }
        return try {
            if (ad.isDiscovering) ad.cancelDiscovery()
            found.clear()
            val ok = ad.startDiscovery()
            scanning = ok
            ok
        } catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    fun stop(ctx: Context) {
        try { Bt.adapter(ctx)?.cancelDiscovery() } catch (_: Exception) { }
        scanning = false
    }

    fun kindOf(name: String, cls: Int): String {
        val n = name.uppercase()
        val obdWords = listOf("OBD", "ELM", "VGATE", "V-LINK", "VLINK", "KONNWEI", "VEEPEAK", "OBDLINK", "SCANTOOL")
        if (obdWords.any { n.contains(it) }) return "obd"
        if (cls == 0x0420) return "car"
        return when (cls and 0x1F00) {
            0x0200 -> "phone"
            0x0100 -> "tablet"
            0x0400 -> "audio"
            else -> "other"
        }
    }

    @SuppressLint("MissingPermission")
    fun json(ctx: Context): String {
        Bt.refreshAll(ctx)
        val prefs = Prefs(ctx)
        val ad = Bt.adapter(ctx)
        val rows = LinkedHashMap<String, JSONObject>()
        val bondedSet = HashSet<String>()
        for (d in Bt.bonded(ctx)) {
            bondedSet.add(d.address)
            val cl = try { d.bluetoothClass?.deviceClass ?: -1 } catch (_: Exception) { -1 }
            rows[d.address] = JSONObject().put("n", Bt.nameOf(d)).put("a", d.address)
                .put("b", 12).put("r", 0).put("k", kindOf(Bt.nameOf(d), cl))
        }
        for (f in found.values) {
            val nm = if (f.name.isEmpty()) f.addr else f.name
            val ex = rows[f.addr]
            if (ex != null) {
                ex.put("r", f.rssi)
            } else {
                rows[f.addr] = JSONObject().put("n", nm).put("a", f.addr).put("b", 10)
                    .put("r", f.rssi).put("k", kindOf(nm, f.cls))
            }
        }
        val arr = JSONArray()
        for ((addr, o) in rows) {
            val conn = Store.btConn.containsKey(addr)
            val isObd = addr == prefs.obdAddr
            o.put("c", conn)
            o.put("o", isObd)
            o.put("oc", isObd && Store.obd.live)
            arr.put(o)
        }
        return JSONObject()
            .put("scanning", scanning)
            .put("scanPerm", Bt.hasScanPerm(ctx))
            .put("on", ad?.isEnabled ?: false)
            .put("list", arr)
            .toString()
    }

    @SuppressLint("MissingPermission")
    fun pair(ctx: Context, addr: String): Boolean {
        if (!Bt.hasPerm(ctx)) return false
        return try {
            val ad = Bt.adapter(ctx) ?: return false
            try { ad.cancelDiscovery() } catch (_: Exception) { }
            ad.getRemoteDevice(addr).createBond()
        } catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    fun unpair(ctx: Context, addr: String) {
        try {
            val d = Bt.adapter(ctx)?.getRemoteDevice(addr) ?: return
            d.javaClass.getMethod("removeBond").invoke(d)
        } catch (_: Exception) { }
    }

    @SuppressLint("MissingPermission")
    fun link(ctx: Context, addr: String) {
        val d = Bt.bonded(ctx).firstOrNull { it.address == addr } ?: return
        Bt.connectDev(ctx, d)
    }

    fun unlink(ctx: Context, addr: String) {
        Bt.disconnectDev(ctx, addr)
    }
}
