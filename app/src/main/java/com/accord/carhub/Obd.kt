package com.accord.carhub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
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
    @Volatile private var curLink: ObdLink? = null
    /** أمر مخصص (قراءة فقط) ينتظر التنفيذ في الدورة القادمة */
    @Volatile var customCmd: String? = null
    @Volatile var wantScan = false
    @Volatile var wantClear = false
    @Volatile var wantFull = false

    private fun alive(g: Int): Boolean = gen.get() == g

    private fun closeSock() {
        try { curSock?.close() } catch (_: Exception) { }
        curSock = null
        try { curLink?.close() } catch (_: Exception) { }
        curLink = null
    }

    /** يشغّل خيط واحد فقط للقطعة (لا يتكرر مهما انطلب) */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        val pr = Prefs(app)
        val addr = pr.obdAddr
        val wifi = pr.obdMode == "wifi"
        synchronized(this) {
            if (active || Store.obdManualOff) return
            if (wifi) {
                if (pr.obdHost.isBlank()) return
            } else if (addr.isEmpty() || !Bt.hasPerm(app)) return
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
        Store.pst = emptyMap()
        Store.pids = emptyMap()
        Store.supScanned = false
        Store.obdEcu = false
        Store.adapterJson = null
    }

    /** حدود منطقية لكل قراءة: خارجها تعتبر قراءة خاطئة وما تنعرض */
    private val RANGE: Map<String, Pair<Double, Double>> = mapOf(
        "speed" to Pair(0.0, 300.0), "rpm" to Pair(0.0, 10000.0), "coolant" to Pair(-30.0, 150.0),
        "load" to Pair(0.0, 100.0), "throttle" to Pair(0.0, 100.0), "maf" to Pair(0.0, 700.0),
        "fuel" to Pair(0.0, 100.0), "volts" to Pair(5.0, 32.0),
        "stft" to Pair(-100.0, 100.0), "ltft" to Pair(-100.0, 100.0), "fuelP" to Pair(0.0, 765.0),
        "map" to Pair(5.0, 255.0), "timing" to Pair(-64.0, 64.0), "iat" to Pair(-40.0, 150.0),
        "runtime" to Pair(0.0, 65535.0), "milDist" to Pair(0.0, 65535.0), "clrDist" to Pair(0.0, 65535.0),
        "baro" to Pair(30.0, 110.0), "ctrlV" to Pair(5.0, 20.0), "ambient" to Pair(-40.0, 80.0),
        "oil" to Pair(-30.0, 180.0), "fuelRate" to Pair(0.0, 200.0)
    )

    private val DTC_RE = Regex("^[PCBU][0-3][0-9A-F]{3}$")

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
        val s = resp.replace(Regex("\\s"), "").uppercase()
        val i = s.indexOf(prefix)
        if (i < 0) return null
        return s.substring(i + prefix.length).chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
    }

    private fun codeOf(a: Int, b: Int): String {
        val letter = "PCBU"[(a shr 6) and 3]
        val d2 = (a shr 4) and 3
        val d3 = (a and 0xF).toString(16)
        val rest = b.toString(16).padStart(2, '0')
        return "$letter$d2$d3$rest".uppercase()
    }

    private fun isHex(s: String): Boolean = s.isNotEmpty() && s.all { (it in '0'..'9') || (it in 'A'..'F') }

    /** يفك ردود ELM (سطر واحد أو عدة إطارات) إلى رسائل hex بدون مسافات */
    private fun messages(raw: String): List<String> {
        val out = ArrayList<String>()
        var buf: StringBuilder? = null
        for (ln in raw.split('\r', '\n')) {
            val s = ln.replace(" ", "").uppercase()
            if (s.isEmpty()) continue
            if (s.length >= 2 && s[1] == ':' && isHex(s.substring(0, 1))) {
                val b0 = buf
                if (b0 != null) b0.append(s.substring(2))
                continue
            }
            if (!isHex(s)) continue
            if (s.length == 3) {
                val b1 = buf
                if (b1 != null) out.add(b1.toString())
                buf = StringBuilder()
                continue
            }
            val b2 = buf
            if (b2 != null) { out.add(b2.toString()); buf = null }
            out.add(s)
        }
        val b3 = buf
        if (b3 != null) out.add(b3.toString())
        return out
    }

    /** أكواد الأعطال: في سيارات CAN أول بايت بعد 43/47/4A هو العدد، وفي غيرها أزواج مباشرة */
    private fun dtcFrom(raw: String, prefix: String, can: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        for (m in messages(raw)) {
            if (!m.startsWith(prefix)) continue
            val bs = m.substring(prefix.length).chunked(2).mapNotNull { it.toIntOrNull(16) }
            val data = if (can && bs.isNotEmpty()) bs.drop(1) else bs
            var k = 0
            while (k + 1 < data.size) {
                val a = data[k]
                val b = data[k + 1]
                k += 2
                if (a == 0 && b == 0) continue
                if (a == 0xFF && b == 0xFF) continue
                val code = codeOf(a, b)
                if (DTC_RE.matches(code)) out.add(code)
            }
        }
        return out.toList()
    }

    private fun vinFrom(raw: String): String {
        val sb = StringBuilder()
        for (m in messages(raw)) {
            val i = m.indexOf("4902")
            if (i < 0) continue
            val bs = m.substring(i + 4).chunked(2).mapNotNull { it.toIntOrNull(16) }.drop(1)
            for (x in bs) if (x in 33..126) sb.append(x.toChar())
        }
        return if (sb.length > 17) sb.substring(0, 17) else sb.toString()
    }

    /** الفحص الشامل: الأعطال، الجاهزية، رقم الهيكل، اللقطة المجمدة */
    private fun fullCheck(raw: (String) -> String, can: Boolean): String {
        val o = JSONObject()
        o.put("t", System.currentTimeMillis())
        o.put("can", can)
        val modes = listOf(Triple("stored", "03", "43"), Triple("pending", "07", "47"), Triple("permanent", "0A", "4A"))
        for (md in modes) {
            val r = raw(md.second)
            val u = r.uppercase()
            val s = JSONObject()
            if (u.contains("?")) {
                s.put("st", "adapter")
            } else if (messages(r).any { it.startsWith(md.third) }) {
                s.put("st", "ok")
                s.put("codes", JSONArray(dtcFrom(r, md.third, can)))
            } else if (u.contains("NO DATA")) {
                s.put("st", "nodata")
            } else {
                s.put("st", "none")
            }
            o.put(md.first, s)
        }
        // لمبة الفحص + جاهزية المراقبات
        val r1 = raw("0101")
        val b1 = bytes(r1, "4101")
        val mon = JSONObject()
        if (r1.contains("?")) mon.put("st", "adapter")
        else if (b1 != null && b1.size >= 4) {
            mon.put("st", "ok")
            mon.put("a", b1[0]); mon.put("b", b1[1]); mon.put("c", b1[2]); mon.put("d", b1[3])
        } else mon.put("st", if (r1.uppercase().contains("NO DATA")) "nodata" else "none")
        o.put("mon", mon)
        // رقم الهيكل
        val rv = raw("0902")
        val vin = JSONObject()
        if (rv.contains("?")) vin.put("st", "adapter")
        else {
            val v = vinFrom(rv)
            if (v.length >= 11) { vin.put("st", "ok"); vin.put("v", v) }
            else vin.put("st", if (rv.uppercase().contains("NO DATA")) "nodata" else "none")
        }
        o.put("vin", vin)
        // اللقطة المجمدة
        val rf = raw("020200")
        val ff = JSONObject()
        val bf = bytes(rf, "420200")
        if (rf.contains("?")) ff.put("st", "adapter")
        else if (bf != null && bf.size >= 2) {
            ff.put("st", "ok")
            if (bf[0] == 0 && bf[1] == 0) ff.put("code", "") else ff.put("code", codeOf(bf[0], bf[1]))
            if (!(bf[0] == 0 && bf[1] == 0)) {
                bytes(raw("020D00"), "420D00")?.getOrNull(0)?.let { ff.put("speed", it) }
                bytes(raw("020C00"), "420C00")?.let { if (it.size >= 2) ff.put("rpm", (it[0] * 256 + it[1]) / 4) }
                bytes(raw("020500"), "420500")?.getOrNull(0)?.let { ff.put("coolant", it - 40) }
                bytes(raw("020400"), "420400")?.getOrNull(0)?.let { ff.put("load", it * 100 / 255) }
            }
        } else ff.put("st", if (rf.uppercase().contains("NO DATA")) "nodata" else "none")
        o.put("ff", ff)
        return o.toString()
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
        val pr = Prefs(ctx)
        val wifi = pr.obdMode == "wifi"
        val ad = if (wifi) null else (Bt.adapter(ctx) ?: return)
        var fails = 0
        var pref: String? = null
        while (alive(g)) {
            var link: ObdLink? = null
            var okSince = 0L
            try {
                Store.obdStatus = if (fails == 0) "جاري الاتصال بجهاز OBD..." else "جاري الاتصال بجهاز OBD (محاولة ${fails + 1})..."
                var kind = "bt"
                val lk: ObdLink
                if (wifi) {
                    kind = "wifi"
                    lk = WifiLink.open(ctx, pr.obdHost.trim(), pr.obdPort)
                } else {
                    val adp = ad ?: throw IOException("no bluetooth")
                    val dev = adp.getRemoteDevice(addr)
                    try { adp.cancelDiscovery() } catch (_: Exception) { }
                    val t = dev.type
                    val ble = if (t == BluetoothDevice.DEVICE_TYPE_LE) true
                    else if (t == BluetoothDevice.DEVICE_TYPE_DUAL || t == BluetoothDevice.DEVICE_TYPE_UNKNOWN) {
                        if (pref != null && fails < 3) pref == "ble" else fails % 2 == 1
                    } else false
                    if (ble) {
                        kind = "ble"
                        lk = BleLink.open(ctx, dev)
                    } else {
                        lk = BtLink(openSocket(dev, g))
                    }
                }
                if (!alive(g)) {
                    try { lk.close() } catch (_: Exception) { }
                    break
                }
                link = lk
                curLink = lk
                val ins = lk.ins
                val out = lk.out

                fun raw(c: String): String {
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
                    return sb.toString()
                }

                fun cmd(c: String): String = raw(c).replace("\r", " ").replace("\n", " ").trim()

                if (cmd("ATZ").isBlank() && cmd("ATI").isBlank()) throw IOException("adapter silent")
                cmd("ATE0"); cmd("ATL0"); cmd("ATS0"); cmd("ATH0"); cmd("ATSP0")
                val ati = cmd("ATI")
                val stdi = cmd("STDI")
                fun publishAdapter() {
                    val o = JSONObject()
                    o.put("ati", ati.take(40))
                    o.put("stn", if (stdi.isBlank() || stdi.contains("?")) "" else stdi.take(40))
                    o.put("proto", cmd("ATDP").take(60))
                    o.put("link", kind)
                    Store.adapterJson = o.toString()
                }
                okSince = System.currentTimeMillis()
                pref = kind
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
                publishAdapter()
                val pst = HashMap<String, String>()
                fun known(pid: Int): Boolean = Store.supScanned && sup.size > 3

                // سبب عدم ظهور القراءة: القطعة ما تفهم الأمر / السيارة ما تدعمه / مدعوم لكن ما رد
                fun why(r: String, pid: Int): String {
                    val u = r.uppercase()
                    return if (u.contains("?")) "adapter"
                    else if (known(pid)) (if (sup.contains(pid)) "none" else "car")
                    else if (u.contains("NO DATA") && Store.obdEcu) "car"
                    else "none"
                }

                fun rd(key: String, pid: Int, min: Int): List<Int>? {
                    if (known(pid) && !sup.contains(pid)) { pst[key] = "car"; return null }
                    val hx = pid.toString(16).uppercase().padStart(2, '0')
                    val r = cmd("01" + hx)
                    val bs = bytes(r, "41" + hx)
                    if (bs != null && bs.size >= min) { pst[key] = "ok"; return bs }
                    pst[key] = why(r, pid)
                    return null
                }

                fun inRange(key: String, v: Double): Boolean {
                    val r = RANGE[key] ?: return true
                    if (v < r.first || v > r.second) { pst[key] = "bad"; return false }
                    return true
                }

                fun isCan(): Boolean {
                    val p = cmd("ATDPN").uppercase().replace("A", "").trim()
                    return p.isNotEmpty() && p[0] in '6'..'9'
                }
                val pm = HashMap<String, Double>()
                var xi = 0
                var miss = 0
                var n = 0

                while (alive(g)) {
                    var d = Store.obd
                    var got = false
                    rd("speed", 0x0D, 1)?.let { got = true; if (inRange("speed", it[0].toDouble())) d = d.copy(speed = it[0]) }
                    rd("rpm", 0x0C, 2)?.let { got = true; val v = (it[0] * 256 + it[1]) / 4; if (inRange("rpm", v.toDouble())) d = d.copy(rpm = v) }
                    if (n % 3 == 0) {
                        rd("coolant", 0x05, 1)?.let { got = true; val v = it[0] - 40; if (inRange("coolant", v.toDouble())) d = d.copy(coolant = v) }
                        rd("load", 0x04, 1)?.let { val v = it[0] * 100 / 255; if (inRange("load", v.toDouble())) d = d.copy(load = v) }
                        rd("throttle", 0x11, 1)?.let { val v = it[0] * 100 / 255; if (inRange("throttle", v.toDouble())) d = d.copy(throttle = v) }
                        rd("maf", 0x10, 2)?.let { val v = (it[0] * 256 + it[1]) / 100.0; if (inRange("maf", v)) d = d.copy(maf = v) }
                    }
                    if (n % 6 == 0) {
                        rd("fuel", 0x2F, 1)?.let { val v = it[0] * 100 / 255; if (inRange("fuel", v.toDouble())) d = d.copy(fuel = v) }
                        val rv = cmd("ATRV")
                        val vv = Regex("([0-9]+\\.?[0-9]*)\\s*V", RegexOption.IGNORE_CASE).find(rv)
                            ?.groupValues?.get(1)?.toDoubleOrNull()
                        if (vv != null) {
                            if (inRange("volts", vv)) { d = d.copy(volts = vv); pst["volts"] = "ok" }
                        } else pst["volts"] = if (rv.contains("?")) "adapter" else "none"
                    }
                    if (got) miss = 0 else miss++
                    val ecu = miss < 4
                    Store.obdEcu = ecu
                    // القطعة نفسها سكتت (مثلاً انقطع الواي فاي): نعيد الاتصال بدل ما نبقى معلّقين
                    if (!ecu && miss % 8 == 0 && cmd("ATI").isBlank()) throw IOException("adapter silent")
                    Store.obdStatus = if (ecu) "متصل" else "القطعة متصلة لكن السيارة مطفأة أو ما ترد"
                    if (ecu && !Store.supScanned) { scanSup(); publishAdapter() }
                    if (!ecu) {
                        // السيارة ما ترد: نمسح القيم القديمة بدل ما نعرض أرقام قديمة
                        for (k in pst.keys.toList()) if (k != "volts") pst[k] = "none"
                        pm.clear()
                        Store.pids = HashMap(pm)
                    }
                    if (known(0)) {
                        for (e in EXTRA) if (!sup.contains(e.pid)) pst[e.key] = "car"
                    }

                    // قراءة حساس إضافي واحد في كل دورة (للحفاظ على السرعة)
                    if (ecu && Store.supScanned) {
                        val list = EXTRA.filter { sup.contains(it.pid) }
                        if (list.isNotEmpty()) {
                            val e = list[xi % list.size]
                            xi++
                            val hx = e.pid.toString(16).uppercase().padStart(2, '0')
                            val rr = cmd("01" + hx)
                            val bs = bytes(rr, "41" + hx)
                            if (bs != null && bs.isNotEmpty()) {
                                val v = e.dec(bs)
                                if (v != null) {
                                    if (inRange(e.key, v)) {
                                        pm[e.key] = v
                                        pst[e.key] = "ok"
                                    } else pm.remove(e.key)
                                } else pst[e.key] = "none"
                            } else {
                                pm.remove(e.key)
                                pst[e.key] = why(rr, e.pid)
                            }
                            Store.pids = HashMap(pm)
                        }
                    }
                    n++
                    Store.obd = d.copy(live = true)
                    Store.pst = HashMap(pst)

                    if (wantScan) {
                        wantScan = false
                        Store.faultCodes = dtcFrom(raw("03"), "43", isCan())
                    }
                    if (wantFull) {
                        wantFull = false
                        Store.fullJson = fullCheck({ c -> raw(c) }, isCan())
                    }
                    if (wantClear) {
                        wantClear = false
                        val res = JSONObject()
                        res.put("t", System.currentTimeMillis())
                        res.put("before", JSONArray(dtcFrom(raw("03"), "43", isCan())))
                        val r4 = raw("04")
                        val u4 = r4.uppercase()
                        val ms4 = messages(r4)
                        res.put(
                            "st",
                            if (u4.contains("?")) "adapter"
                            else if (ms4.any { it.startsWith("44") }) "sent"
                            else if (ms4.any { it.startsWith("7F04") }) "refused"
                            else if (u4.contains("NO DATA")) "nodata"
                            else "unknown"
                        )
                        sleepAlive(g, 1200)
                        val after = dtcFrom(raw("03"), "43", isCan())
                        Store.faultCodes = after
                        res.put("after", JSONArray(after))
                        val mil = bytes(cmd("0101"), "4101")
                        if (mil != null && mil.isNotEmpty()) res.put("mil", (mil[0] and 0x80) != 0)
                        Store.clearJson = res.toString()
                    }
                    val cc = customCmd
                    if (cc != null) {
                        customCmd = null
                        val rc = raw(cc)
                        val uc = rc.uppercase()
                        val o = JSONObject()
                        o.put("t", System.currentTimeMillis())
                        o.put("cmd", cc)
                        o.put("raw", rc.replace("\r", " ").replace("\n", " ").trim().take(200))
                        o.put("st", if (uc.contains("?")) "adapter" else if (uc.contains("NO DATA")) "nodata" else "ok")
                        val m0 = messages(rc).firstOrNull()
                        if (m0 != null) o.put("hex", m0)
                        Store.customJson = o.toString()
                    }
                    sleepAlive(g, if (ecu) 150L else 1500L)
                }
            } catch (e: Exception) {
                if (!alive(g)) break
                Store.obd = Store.obd.copy(live = false)
                Store.supScanned = false
                Store.obdEcu = false
                Store.pst = emptyMap()
                Store.pids = emptyMap()
                Store.adapterJson = null
                // لو كان ثابت أكثر من 20 ثانية نبدأ العد من جديد، وإلا نزيد الانتظار تدريجياً
                if (okSince > 0 && System.currentTimeMillis() - okSince > 20000) fails = 0
                fails++
                val wait = minOf(30, 3 * (1 shl minOf(fails - 1, 4)))
                Store.obdStatus = "غير متصل - إعادة المحاولة بعد ${wait}ث"
                sleepAlive(g, wait * 1000L)
            } finally {
                try { link?.close() } catch (_: Exception) { }
                if (curLink === link) curLink = null
            }
        }
        if (alive(g)) {
            Store.obd = Store.obd.copy(live = false)
            Store.obdStatus = "غير متصل"
        }
    }
}
