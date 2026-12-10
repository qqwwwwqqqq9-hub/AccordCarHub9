package com.accord.carhub

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.util.UUID
import kotlin.concurrent.thread

/** قراءة بيانات السيارة الحقيقية عبر جهاز ELM327 (بلوتوث) */
object Obd {
    private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    @Volatile private var running = false
    @Volatile var wantScan = false
    @Volatile var wantClear = false

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        val addr = Prefs(app).obdAddr
        if (running || addr.isEmpty() || !Bt.hasPerm(app)) return
        running = true
        thread(isDaemon = true, name = "obd") {
            try { loop(app, addr) } finally { running = false }
        }
    }

    fun restart(ctx: Context) {
        running = false
        try { Thread.sleep(400) } catch (_: Exception) { }
        start(ctx)
    }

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

    @SuppressLint("MissingPermission")
    private fun loop(ctx: Context, addr: String) {
        val ad = Bt.adapter(ctx) ?: return
        while (running) {
            var sock: BluetoothSocket? = null
            try {
                Store.obdStatus = "جاري الاتصال بجهاز OBD..."
                val dev = ad.getRemoteDevice(addr)
                try { ad.cancelDiscovery() } catch (_: Exception) { }
                sock = dev.createRfcommSocketToServiceRecord(SPP)
                sock.connect()
                val ins = sock.inputStream
                val out = sock.outputStream

                fun cmd(c: String): String {
                    out.write((c + "\r").toByteArray())
                    out.flush()
                    val sb = StringBuilder()
                    val end = System.currentTimeMillis() + 4000
                    while (System.currentTimeMillis() < end) {
                        if (ins.available() > 0) {
                            val ch = ins.read().toChar()
                            if (ch == '>') break
                            sb.append(ch)
                        } else Thread.sleep(15)
                    }
                    return sb.toString().replace("\r", " ").replace("\n", " ").trim()
                }

                cmd("ATZ"); cmd("ATE0"); cmd("ATL0"); cmd("ATS0"); cmd("ATH0"); cmd("ATSP0")
                Store.obdStatus = "متصل"

                var n = 0
                while (running) {
                    var d = Store.obd
                    bytes(cmd("010D"), "410D")?.getOrNull(0)?.let { d = d.copy(speed = it) }
                    bytes(cmd("010C"), "410C")?.let { if (it.size >= 2) d = d.copy(rpm = (it[0] * 256 + it[1]) / 4) }
                    if (n % 3 == 0) {
                        bytes(cmd("0105"), "4105")?.getOrNull(0)?.let { d = d.copy(coolant = it - 40) }
                        bytes(cmd("0104"), "4104")?.getOrNull(0)?.let { d = d.copy(load = it * 100 / 255) }
                        bytes(cmd("0111"), "4111")?.getOrNull(0)?.let { d = d.copy(throttle = it * 100 / 255) }
                        bytes(cmd("0110"), "4110")?.let { if (it.size >= 2) d = d.copy(maf = (it[0] * 256 + it[1]) / 100.0) }
                    }
                    if (n % 6 == 0) {
                        bytes(cmd("012F"), "412F")?.getOrNull(0)?.let { d = d.copy(fuel = it * 100 / 255) }
                        Regex("([0-9]+\\.?[0-9]*)\\s*V", RegexOption.IGNORE_CASE).find(cmd("ATRV"))
                            ?.groupValues?.get(1)?.toDoubleOrNull()?.let { d = d.copy(volts = it) }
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
                    Thread.sleep(150)
                }
            } catch (e: Exception) {
                Store.obd = Store.obd.copy(live = false)
                Store.obdStatus = "غير متصل"
                if (running) {
                    try { Thread.sleep(5000) } catch (_: Exception) { }
                }
            } finally {
                try { sock?.close() } catch (_: Exception) { }
            }
        }
        Store.obd = Store.obd.copy(live = false)
        Store.obdStatus = "غير متصل"
    }
}
