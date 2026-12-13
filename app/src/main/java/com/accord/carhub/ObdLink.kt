package com.accord.carhub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** قناة اتصال مع قطعة OBD: بلوتوث كلاسيك أو BLE أو Wi-Fi، كلها بنفس الواجهة */
interface ObdLink {
    val ins: InputStream
    val out: OutputStream
    fun close()
}

/** بلوتوث كلاسيك (RFCOMM) */
class BtLink(private val sock: BluetoothSocket) : ObdLink {
    override val ins: InputStream = sock.inputStream
    override val out: OutputStream = sock.outputStream
    override fun close() {
        try { sock.close() } catch (_: Exception) { }
    }
}

/** Wi-Fi: القطعة تسوي شبكة واي فاي والتطبيق يتصل بعنوانها (غالباً 192.168.0.10 والمنفذ 35000) */
class WifiLink private constructor(private val sock: Socket) : ObdLink {
    override val ins: InputStream = object : InputStream() {
        private val raw: InputStream = sock.getInputStream()

        override fun available(): Int {
            if (sock.isClosed || sock.isInputShutdown) throw IOException("wifi closed")
            return raw.available()
        }

        override fun read(): Int = raw.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = raw.read(b, off, len)
    }
    override val out: OutputStream = sock.getOutputStream()
    override fun close() {
        try { sock.close() } catch (_: Exception) { }
    }

    companion object {
        @Suppress("DEPRECATION")
        fun open(ctx: Context, host: String, port: Int): WifiLink {
            // نربط الاتصال بشبكة الواي فاي نفسها، حتى لو أندرويد يشوفها بدون إنترنت
            var s: Socket? = null
            try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val net = cm.allNetworks.firstOrNull {
                    cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                s = if (net != null) net.socketFactory.createSocket() else Socket()
            } catch (_: Exception) {
                s = null
            }
            val sock = s ?: Socket()
            try {
                sock.connect(InetSocketAddress(host, port), 5000)
                sock.tcpNoDelay = true
            } catch (e: Exception) {
                try { sock.close() } catch (_: Exception) { }
                throw e
            }
            return WifiLink(sock)
        }
    }
}

/** BLE: نلقى خاصية الإشعار وخاصية الكتابة تلقائياً (تغطي أغلب أجهزة ELM327 اللي تشتغل بـ BLE) */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleLink private constructor() : ObdLink {
    private val q = LinkedBlockingQueue<Int>()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var wch: BluetoothGattCharacteristic? = null
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var noResp = false
    private val latch = CountDownLatch(1)
    private val writeSem = Semaphore(0)

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                try { g.discoverServices() } catch (_: Exception) { latch.countDown() }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                closed = true
                latch.countDown()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) { latch.countDown(); return }
            var nch: BluetoothGattCharacteristic? = null
            var wc: BluetoothGattCharacteristic? = null
            for (s in g.services) {
                val u = s.uuid.toString().uppercase()
                if (u.startsWith("00001800") || u.startsWith("00001801")) continue
                var n: BluetoothGattCharacteristic? = null
                var w: BluetoothGattCharacteristic? = null
                for (c in s.characteristics) {
                    val p = c.properties
                    if (n == null && (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) n = c
                    if (w == null && (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) w = c
                }
                if (n != null && w != null) { nch = n; wc = w; break }
            }
            if (nch == null || wc == null) { latch.countDown(); return }
            wch = wc
            noResp = (wc.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0
            try { g.setCharacteristicNotification(nch, true) } catch (_: Exception) { }
            val d = nch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if (d == null) {
                ready = true
                latch.countDown()
            } else {
                val ind = (nch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                d.value = if (ind) android.bluetooth.BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else android.bluetooth.BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (!g.writeDescriptor(d)) { ready = true; latch.countDown() }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: android.bluetooth.BluetoothGattDescriptor, status: Int) {
            ready = true
            latch.countDown()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeSem.release()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            for (b in v) q.offer(b.toInt() and 0xFF)
        }
    }

    override val ins: InputStream = object : InputStream() {
        override fun available(): Int {
            if (closed && q.isEmpty()) throw IOException("ble closed")
            return q.size
        }

        override fun read(): Int {
            val v = q.poll()
            return v ?: -1
        }
    }

    override val out: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            send(byteArrayOf(b.toByte()))
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            send(b.copyOfRange(off, off + len))
        }
    }

    private fun send(data: ByteArray) {
        val g = gatt
        val c = wch
        if (closed || g == null || c == null) throw IOException("ble closed")
        writeSem.drainPermits()
        var i = 0
        while (i < data.size) {
            val end = minOf(data.size, i + 20)
            c.value = data.copyOfRange(i, end)
            c.writeType = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (!g.writeCharacteristic(c)) throw IOException("ble write failed")
            if (!writeSem.tryAcquire(2, TimeUnit.SECONDS)) throw IOException("ble write timeout")
            i = end
        }
    }

    override fun close() {
        closed = true
        val g = gatt
        gatt = null
        try { g?.disconnect() } catch (_: Exception) { }
        try { g?.close() } catch (_: Exception) { }
    }

    companion object {
        fun open(ctx: Context, dev: BluetoothDevice): BleLink {
            val l = BleLink()
            l.gatt = dev.connectGatt(ctx, false, l.cb, BluetoothDevice.TRANSPORT_LE)
            val done = l.latch.await(12, TimeUnit.SECONDS)
            if (!done || !l.ready || l.closed) {
                l.close()
                throw IOException("ble connect failed")
            }
            return l
        }
    }
}
