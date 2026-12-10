package com.accord.carhub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** قراءة بيانات السيارة الحقيقية عبر جهاز ELM327 (بلوتوث) */
object Obd {
    private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private val gen = AtomicInteger(0)
    @Volatile private var active = false
    @Volatile private var curSock: BluetoothSocket? = null
    @Volatile var wantScan = false
    @Volatile var wantClear = false

    private fun alive(g: Int): Boolean = gen.get() == g

    private fun closeSock() {
        try { curSock?.close() } catch (_: Exception) { }
        curSock = null
    }

    /** يشغّل خيط واحد فقط للقطعة (لا يتكرر مهما انطلب) */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        val addr = Prefs(app).obdAddr
        synchronized(this) {
            if (active || Store.obdManualOff || addr.isEmpty() || !Bt.hasPerm(app)) return
            active = true
        }
        val g = gen.incrementAndGet()
        thread(isDaemon = true, name = "obd") {
            try {
                loop(app, addr, g)
            } catch (_: Exception) {
            } finally {
                synchronized(this@Obd) { if (gen.get() == g) active = false }
            }
        }
    }

    /** يوقف الخيط القديم تماماً ثم يبدأ جديد */
    fun restart(ctx: Context) {
        Store.obdManualOff = false
        synchronized(this) { gen.incrementAndGet(); active = false }
        closeSock()
        try { Thread.sleep(400) } catch (_: Exception) { }
        start(ctx)
    }

    /** إيقاف يدوي: لا يعيد الاتصال لين يضغط المستخدم تشغيل */
    fun stop() {
        Store.obdManualOff = true
        synchronized(this) { gen.incrementAndGet(); active = false }
        closeSock()
        Store.obd = Store.obd.copy(live = false)
        Store.obdStatus = "موقوف"
        Store.supScanned = false
        Store.obdEcu = false
    }

    private class Ex(val pid: Int, val key: String, val dec: (List<Int>) -> Double?)

    private val EXTRA: List<Ex> = listOf(
        Ex(0x01, "dtcCount") { b -> (b[0] and 0x7F).toDouble() },
        Ex(0x01, "milOn") { b -> if ((b[0] and 0x80) != 0) 1.0 else 0.0 },
        Ex(0x06, "stft") { b -> (b[0] - 128) * 100.0 / 128.0 },
        Ex(0x07, "ltft") { b -> (b[0] - 128) * 100.0 / 128.0 },
        Ex(0x0A, "fuelP") { b -> b[0] * 3.0 },
        Ex(0x0B, "map") { b -> b[0].toDouble() },
        Ex(0x0E, "timing") { b -> b[0] / 2.0 - 64.0 },
        Ex(0x0F, "iat") { b -> b[0] - 40.0 },
        Ex(0x1F, "runtime") { b -> if (b.size >= 2) (b[0] * 256 + b[1]).toDouble() else null },
        Ex(0x21, "milDist") { b -> if (b.size >= 2) (b[0] * 256 + b[1]).toDouble() else null },
        Ex(0x31, "clrDist") { b -> if (b.size >= 2) (b[0] * 256 + b[1]).toDouble() else null },
        Ex(0x33, "baro") { b -> b[0].toDouble() },
        Ex(0x42, "ctrlV") { b -> if (b.size >= 2) (b[0] * 256 + b[1]) / 1000.0 else null },
        Ex(0x46, "ambient") { b -> b[0] - 40.0 },
        Ex(0x5C, "oil") { b -> b[0] - 40.0 },
        Ex(0x5E, "fuelRate") { b -> if (b.size >= 2) (b[0] * 256 + b[1]) / 20.0 else null }
    )

    private fun bytes(resp: String, prefix: String): List<Int>? {
        val s = resp.replace(" ", "").replace("\n", "").uppercase()
        val i = s.indexOf(prefix)
        if (i < 0) return null
        return s.substring(i + prefix.length).chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
    }

    private fun parseDtc(resp: String): List<String> {
        val bs = bytes(resp, "43") ?: return emptyList()
        val out = mutableListOf<String>()
        var i = 0
        while (i + 1 < bs.size) {
            val a = bs[i]
            val b = bs[i + 1]
            i += 2
            if (a == 0 && b == 0) continue
            val letter = "PCBU"[(a shr 6) and 3]
            val d2 = (a shr 4) and 3
            val d3 = (a and 0xF).toString(16)
            val rest = b.toString(16).padStart(2, '0')
            out.add("$letter$d2$d3$rest".uppercase())
        }
        return out
    }

    private fun sleepAlive(g: Int, ms: Long) {
        var left = ms
        while (left > 0 && alive(g)) {
            val step = if (left > 200) 200L else left
            try { Thread.sleep(step) } catch (_: Exception) { }
            left -= step
        }
    }

    /** يجرب 3 طرق للاتصال (بعض أجهزة ELM327 الرخيصة ما تقبل إلا الطريقة الثالثة) */
    @SuppressLint("MissingPermission")
    private fun openSocket(dev: BluetoothDevice, g: Int): BluetoothSocket {
        val makers = listOf<() -> BluetoothSocket>(
            { dev.createRfcommSocketToServiceRecord(SPP) },
            { dev.createInsecureRfcommSocketToServiceRecord(SPP) },
            {
                dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    .invoke(dev, 1) as BluetoothSocket
            }
        )
        var last: Exception? = null
        for (mk in makers) {
            if (!alive(g)) break
            var s: BluetoothSocket? = null
            try {
                s = mk()
                curSock = s
                s.connect()
                return s
            } catch (e: Exception) {
                last = e
                try { s?.close() } catch (_: Exception) { }
                if (curSock === s) curSock = null
                sleepAlive(g, 400)
            }
        }
        throw last ?: IOException("connect failed")
    }

    @SuppressLint("MissingPermission")
    private fun loop(ctx: Context, addr: String, g: Int) {
        val ad = Bt.adapter(ctx) ?: return
        var fails = 0
        while (alive(g)) {
            var sock: BluetoothSocket? = null
            var okSince = 0L
            try {
                Store.obdStatus = if (fails == 0) "جاري الاتصال بجهاز OBD..." else "جاري الاتصال بجهاز OBD (محاولة ${fails + 1})..."
                val dev = ad.getRemoteDevice(addr)
                try { ad.cancelDiscovery() } catch (_: Exception) { }
                sock = openSocket(dev, g)
                val ins = sock.inputStream
                val out = sock.outputStream

                fun cmd(c: String): String {
                    while (ins.available() > 0) ins.read()
                    out.write((c + "\r").toByteArray())
                    out.flush()
                    val sb = StringBuilder()
                    val end = System.currentTimeMillis() + 4000
                    while (System.currentTimeMillis() < end && alive(g)) {
                        if (ins.available() > 0) {
                            val r = ins.read()
                            if (r < 0) throw IOException("closed")
                            val ch = r.toChar()
                            if (ch == '>') break
                            sb.append(ch)
                        } else Thread.sleep(15)
                    }
                    return sb.toString().replace("\r", " ").replace("\n", " ").trim()
                }

                if (cmd("ATZ").isBlank() && cmd("ATI").isBlank()) throw IOException("adapter silent")
                cmd("ATE0"); cmd("ATL0"); cmd("ATS0"); cmd("ATH0"); cmd("ATSP0")
                okSince = System.currentTimeMillis()
                Store.obdStatus = "متصل"
                Store.obd = Store.obd.copy(live = true)

                // اكتشاف الحساسات التي تدعمها السيارة فعلاً
                val sup = mutableSetOf<Int>()
                fun scanSup() {
                    sup.clear()
                    var base = 0
                    while (base <= 0x60 && alive(g)) {
                        val hx = base.toString(16).uppercase().padStart(2, '0')
                        val bs = bytes(cmd("01" + hx), "41" + hx)
                        if (bs == null || bs.size < 4) break
                        for (i in 0 until 32) {
                            if (((bs[i / 8] shr (7 - i % 8)) and 1) == 1) sup.add(base + i + 1)
                        }
                        if (!sup.contains(base + 0x20)) break
                        base += 0x20
                    }
                    Store.supported = sup.toList().sorted()
                    Store.supScanned = sup.isNotEmpty()
                }
                scanSup()
                val pm = HashMap<String, Double>()
                var xi = 0
                var miss = 0
                var n = 0

                while (alive(g)) {
                    var d = Store.obd
                    var got = false
                    bytes(cmd("010D"), "410D")?.getOrNull(0)?.let { d = d.copy(speed = it); got = true }
                    bytes(cmd("010C"), "410C")?.let { if (it.size >= 2) { d = d.copy(rpm = (it[0] * 256 + it[1]) / 4); got = true } }
                    if (n % 3 == 0) {
                        bytes(cmd("0105"), "4105")?.getOrNull(0)?.let { d = d.copy(coolant = it - 40); got = true }
                        bytes(cmd("0104"), "4104")?.getOrNull(0)?.let { d = d.copy(load = it * 100 / 255) }
                        bytes(cmd("0111"), "4111")?.getOrNull(0)?.let { d = d.copy(throttle = it * 100 / 255) }
                        bytes(cmd("0110"), "4110")?.let { if (it.size >= 2) d = d.copy(maf = (it[0] * 256 + it[1]) / 100.0) }
                    }
                    if (n % 6 == 0) {
                        bytes(cmd("012F"), "412F")?.getOrNull(0)?.let { d = d.copy(fuel = it * 100 / 255) }
                        Regex("([0-9]+\\.?[0-9]*)\\s*V", RegexOption.IGNORE_CASE).find(cmd("ATRV"))
                            ?.groupValues?.get(1)?.toDoubleOrNull()?.let { d = d.copy(volts = it) }
                    }
                    if (got) miss = 0 else miss++
                    val ecu = miss < 4
                    Store.obdEcu = ecu
                    Store.obdStatus = if (ecu) "متصل" else "القطعة متصلة لكن السيارة مطفأة أو ما ترد"
                    if (ecu && !Store.supScanned) scanSup()

                    // قراءة حساس إضافي واحد في كل دورة (للحفاظ على السرعة)
                    if (ecu && Store.supScanned) {
                        val list = EXTRA.filter { sup.contains(it.pid) }
                        if (list.isNotEmpty()) {
                            val e = list[xi % list.size]
                            xi++
                            val hx = e.pid.toString(16).uppercase().padStart(2, '0')
                            val bs = bytes(cmd("01" + hx), "41" + hx)
                            if (bs != null && bs.isNotEmpty()) {
                                val v = e.dec(bs)
                                if (v != null) {
                                    pm[e.key] = v
                                    Store.pids = HashMap(pm)
                                }
                            }
                        }
                    }
                    n++
                    Store.obd = d.copy(live = true)

                    if (wantScan) {
                        wantScan = false
                        Store.faultCodes = parseDtc(cmd("03"))
                    }
                    if (wantClear) {
                        wantClear = false
                        cmd("04")
                        Store.faultCodes = emptyList()
                    }
                    sleepAlive(g, if (ecu) 150L else 1500L)
                }
            } catch (e: Exception) {
                if (!alive(g)) break
                Store.obd = Store.obd.copy(live = false)
                Store.supScanned = false
                Store.obdEcu = false
                // لو كان ثابت أكثر من 20 ثانية نبدأ العد من جديد، وإلا نزيد الانتظار تدريجياً
                if (okSince > 0 && System.currentTimeMillis() - okSince > 20000) fails = 0
                fails++
                val wait = minOf(30, 3 * (1 shl minOf(fails - 1, 4)))
                Store.obdStatus = "غير متصل - إعادة المحاولة بعد ${wait}ث"
                sleepAlive(g, wait * 1000L)
            } finally {
                try { sock?.close() } catch (_: Exception) { }
                if (curSock === sock) curSock = null
            }
        }
        if (alive(g)) {
            Store.obd = Store.obd.copy(live = false)
            Store.obdStatus = "غير متصل"
        }
    }
}
