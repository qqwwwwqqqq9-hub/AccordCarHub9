package com.accord.carhub

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.view.WindowManager
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** الجسر بين واجهة الويب والميزات الحقيقية في أندرويد (يُستدعى من JS باسم Android) */
class Bridge(private val act: MainActivity) {
    private val ctx = act.applicationContext
    private val prefs = Prefs(ctx)

    private fun granted(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** القيمة تنعرض فقط لو آخر قراءة ناجحة، وإلا null (بدون أصفار وهمية ولا قيم قديمة) */
    private fun okv(key: String, v: Any): Any = if (Store.pst[key] == "ok") v else JSONObject.NULL

    @JavascriptInterface
    fun state(): String {
        val o = JSONObject()
        val d = Store.obd
        o.put("btName", Store.btConnectedName ?: JSONObject.NULL)
        o.put("btAddr", Store.btConnectedAddr ?: JSONObject.NULL)
        o.put("btBusy", Store.btBusy)
        o.put("obdAddr", prefs.obdAddr)
        o.put("obdName", prefs.obdName)
        o.put("obdStatus", Store.obdStatus)
        o.put("ecu", Store.obdEcu)
        o.put("res", prefs.resPct)
        o.put("obdOff", Store.obdManualOff)
        o.put("obdMode", prefs.obdMode)
        o.put("obdHost", prefs.obdHost)
        o.put("obdPort", prefs.obdPort)
        val aj = Store.adapterJson
        if (aj != null) { try { o.put("adapter", JSONObject(aj)) } catch (_: Exception) { } }
        val cj = Store.clearJson
        if (cj != null) { try { o.put("clear", JSONObject(cj)) } catch (_: Exception) { } }
        val uj = Store.customJson
        if (uj != null) { try { o.put("custom", JSONObject(uj)) } catch (_: Exception) { } }
        o.put(
            "obd", JSONObject()
                .put("live", d.live)
                .put("speed", okv("speed", d.speed))
                .put("rpm", okv("rpm", d.rpm))
                .put("coolant", okv("coolant", d.coolant))
                .put("volts", okv("volts", d.volts))
                .put("fuel", okv("fuel", d.fuel))
                .put("load", okv("load", d.load))
                .put("throttle", okv("throttle", d.throttle))
                .put("maf", okv("maf", d.maf))
        )
        o.put("sup", JSONArray(Store.supported))
        val ps = JSONObject()
        for ((k, v) in Store.pst) ps.put(k, v)
        o.put("pst", ps)
        val fj = Store.fullJson
        if (fj != null) { try { o.put("full", JSONObject(fj)) } catch (_: Exception) { } }
        o.put("supScanned", Store.supScanned)
        val pj = JSONObject()
        for ((k, v) in Store.pids) pj.put(k, v)
        o.put("pids", pj)
        val f = Store.faultCodes
        if (f != null) o.put("faults", JSONArray(f)) else o.put("faults", JSONObject.NULL)
        o.put("media", Media.info(ctx))
        o.put("notifAccess", Media.access(ctx))
        o.put("overlayOk", Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx))
        return o.toString()
    }

    @JavascriptInterface fun art(): String = Media.art(ctx)
    @JavascriptInterface fun hasKey(): Boolean = prefs.apiKey.isNotBlank()

    // ───────── البلوتوث و OBD ─────────
    @JavascriptInterface
    fun btDevices(): String {
        val arr = JSONArray()
        for (d in Bt.bonded(ctx)) {
            arr.put(
                JSONObject().put("n", Bt.nameOf(d)).put("a", d.address)
                    .put("c", d.address == Store.btConnectedAddr)
            )
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun btConnect(addr: String) {
        val dev = Bt.bonded(ctx).firstOrNull { it.address == addr } ?: return
        prefs.deviceAddr = dev.address
        prefs.deviceName = Bt.nameOf(dev)
        Store.manualDisconnect = false
        Store.btBusy = true
        Bt.connect(ctx, dev)
        AutoConnect.run(ctx)
    }

    @JavascriptInterface fun btDisconnect() { Bt.disconnect(ctx) }

    @JavascriptInterface
    fun setObd(addr: String) {
        // أجهزة BLE غالباً ما تنقرن، فنقبلها من البحث مباشرة
        var found: android.bluetooth.BluetoothDevice? = Bt.bonded(ctx).firstOrNull { it.address == addr }
        if (found == null) {
            found = try { Bt.adapter(ctx)?.getRemoteDevice(addr) } catch (_: Exception) { null }
        }
        val dev = found ?: return
        prefs.obdMode = "bt"
        prefs.obdAddr = dev.address
        prefs.obdName = Bt.nameOf(dev)
        BtScan.stop(ctx)
        Thread { Obd.restart(ctx) }.start()
    }

    // ───────── VIP: طلبات Firestore من الخلفية (بدون مشاكل CORS) ─────────
    private val vipRes = java.util.concurrent.ConcurrentHashMap<String, String>()

    @JavascriptInterface
    fun vipReq(id: String, method: String, url: String, body: String): Boolean {
        if (!url.startsWith("https://firestore.googleapis.com/")) return false
        if (method != "GET" && method != "PATCH") return false
        if (id.isEmpty() || id.length > 40) return false
        vipRes.remove(id)
        Thread {
            var res = JSONObject().put("code", -1).toString()
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                try {
                    c.requestMethod = method
                } catch (_: Exception) {
                    c.requestMethod = "POST"
                    c.setRequestProperty("X-HTTP-Method-Override", method)
                }
                if (method != "GET") {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val txt = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                res = JSONObject().put("code", code).put("body", txt).toString()
                c.disconnect()
            } catch (_: Exception) {
            }
            vipRes[id] = res
        }.start()
        return true
    }

    @JavascriptInterface
    fun vipPoll(id: String): String = vipRes.remove(id) ?: ""

    /** معرّف ثابت للجهاز (يبقى بعد إعادة تثبيت التطبيق) */
    @JavascriptInterface
    fun devId(): String = try {
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
    } catch (_: Exception) {
        ""
    }

    /** القطعة عبر Wi-Fi: العنوان والمنفذ (غالباً 192.168.0.10 و 35000) */
    @JavascriptInterface
    fun obdWifi(host: String, port: Int) {
        val h = host.trim()
        if (h.isEmpty() || h.length > 60 || !h.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return
        prefs.obdHost = h
        prefs.obdPort = port.coerceIn(1, 65535)
        prefs.obdMode = "wifi"
        Thread { Obd.restart(ctx) }.start()
    }

    /** الرجوع للبلوتوث */
    @JavascriptInterface
    fun obdUseBt() {
        prefs.obdMode = "bt"
        Thread { Obd.restart(ctx) }.start()
    }

    /** أمر قراءة مخصص: نقبل فقط أوامر القراءة (01 و 02 و 09 و 22) بحروف hex */
    @JavascriptInterface
    fun obdRaw(cmd: String): Boolean {
        val c = cmd.trim().uppercase().replace(" ", "")
        if (c.length < 4 || c.length > 12 || c.length % 2 != 0) return false
        if (!c.all { (it in '0'..'9') || (it in 'A'..'F') }) return false
        if (!(c.startsWith("01") || c.startsWith("02") || c.startsWith("09") || c.startsWith("22"))) return false
        Obd.customCmd = c
        return true
    }

    // بحث واقتران واتصال متعدد من داخل التطبيق
    @JavascriptInterface fun btScan(): Boolean = BtScan.start(ctx)
    @JavascriptInterface fun btStopScan() { BtScan.stop(ctx) }
    @JavascriptInterface fun btNearby(): String = BtScan.json(ctx)
    @JavascriptInterface fun btPair(addr: String): Boolean = BtScan.pair(ctx, addr)
    @JavascriptInterface fun btUnpair(addr: String) { BtScan.unpair(ctx, addr) }
    @JavascriptInterface fun btLink(addr: String) { BtScan.link(ctx, addr) }
    @JavascriptInterface fun btUnlink(addr: String) { BtScan.unlink(ctx, addr) }
    @JavascriptInterface fun setRes(p: Int) { prefs.resPct = p.coerceIn(50, 100); act.applyRes(prefs.resPct) }
    @JavascriptInterface fun obdStop() { Obd.stop() }
    @JavascriptInterface fun obdStart() { Thread { Obd.restart(ctx) }.start() }

    @JavascriptInterface fun obdFull() { Obd.wantFull = true }

    // بلوتوث هذا الجهاز: الاسم وإمكانية الظهور
    @JavascriptInterface
    fun btSelf(): String {
        val o = JSONObject()
        o.put("name", Bt.selfName(ctx))
        o.put("orig", prefs.btOrigName)
        o.put("disc", Bt.isDiscoverable(ctx))
        o.put("perm", Bt.hasPerm(ctx))
        return o.toString()
    }

    @JavascriptInterface
    fun btSetName(n: String): Boolean {
        val nm = n.trim().take(40)
        if (nm.isEmpty() || !Bt.hasPerm(ctx)) return false
        if (prefs.btOrigName.isEmpty()) prefs.btOrigName = Bt.selfName(ctx)
        return Bt.setSelfName(ctx, nm)
    }

    @JavascriptInterface
    fun btRestoreName(): Boolean {
        val o = prefs.btOrigName
        if (o.isEmpty() || !Bt.hasPerm(ctx)) return false
        return Bt.setSelfName(ctx, o)
    }

    @JavascriptInterface
    fun btDiscoverable() {
        act.runOnUiThread {
            try {
                val i = Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                i.putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                act.startActivity(i)
            } catch (_: Exception) { }
        }
    }

    @JavascriptInterface fun obdScan() { Obd.wantScan = true }
    @JavascriptInterface fun obdClear() { Obd.wantClear = true }

    // ───────── الصوت والوسائط ─────────
    @JavascriptInterface fun speak(text: String) { Speaker.say(ctx, text) }
    @JavascriptInterface fun mediaCmd(c: String) { Media.cmd(ctx, c) }

    @JavascriptInterface
    fun setVolume(pct: Int) {
        val am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct.coerceIn(0, 100) / 100), 0)
    }

    @JavascriptInterface
    fun setBrightness(f: Double) {
        act.runOnUiThread {
            val lp = act.window.attributes
            lp.screenBrightness = if (f < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else f.toFloat().coerceIn(0.05f, 1f)
            act.window.attributes = lp
        }
    }

    // ───────── الاتصال ─────────
    @JavascriptInterface
    fun call(num: String) {
        act.runOnUiThread {
            val uri = Uri.parse("tel:" + Uri.encode(num))
            val i = if (granted(Manifest.permission.CALL_PHONE)) Intent(Intent.ACTION_CALL, uri) else Intent(Intent.ACTION_DIAL, uri)
            try { act.startActivity(i) } catch (e: Exception) {
                try { act.startActivity(Intent(Intent.ACTION_DIAL, uri)) } catch (_: Exception) { }
            }
        }
    }

    @JavascriptInterface
    fun contacts(): String {
        val arr = JSONArray()
        if (!granted(Manifest.permission.READ_CONTACTS)) return arr.toString()
        try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            )?.use { c ->
                var n = 0
                while (c.moveToNext() && n < 300) {
                    arr.put(JSONObject().put("n", c.getString(0) ?: "").put("num", c.getString(1) ?: ""))
                    n++
                }
            }
        } catch (_: Exception) { }
        return arr.toString()
    }

    @JavascriptInterface
    fun calls(): String {
        val arr = JSONArray()
        if (!granted(Manifest.permission.READ_CALL_LOG)) return arr.toString()
        try {
            ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE),
                null, null, CallLog.Calls.DATE + " DESC"
            )?.use { c ->
                var n = 0
                while (c.moveToNext() && n < 30) {
                    val ty = when (c.getInt(2)) {
                        CallLog.Calls.INCOMING_TYPE -> 1
                        CallLog.Calls.OUTGOING_TYPE -> 2
                        else -> 3
                    }
                    arr.put(
                        JSONObject().put("num", c.getString(0) ?: "").put("n", c.getString(1) ?: "")
                            .put("ty", ty).put("t", c.getLong(3))
                    )
                    n++
                }
            }
        } catch (_: Exception) { }
        return arr.toString()
    }

    // ───────── التطبيقات والنظام ─────────
    @JavascriptInterface
    fun apps(): String {
        val arr = JSONArray()
        try {
            val pm = ctx.packageManager
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val list = pm.queryIntentActivities(i, 0)
                .filter { it.activityInfo.packageName != ctx.packageName }
                .map { Pair(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
                .sortedBy { it.first }
            for (p in list) arr.put(JSONObject().put("n", p.first).put("p", p.second))
        } catch (_: Exception) { }
        return arr.toString()
    }

    @JavascriptInterface
    fun launchApp(pkg: String) {
        act.runOnUiThread {
            val i = ctx.packageManager.getLaunchIntentForPackage(pkg)
            if (i != null) act.startActivity(i) else Speaker.say(ctx, "التطبيق غير مثبت")
        }
    }

    @JavascriptInterface
    fun sys(what: String) {
        val i = when (what) {
            "bt" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))
            "notif" -> Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))
        }
        act.runOnUiThread { try { act.startActivity(i) } catch (_: Exception) { } }
    }

    // ───────── الإعدادات والموقع ─────────
    @JavascriptInterface
    fun setPref(k: String, v: String) {
        when (k) {
            "name" -> prefs.userName = v
            "autoOpen" -> prefs.autoOpen = v == "1"
            "autoConn" -> prefs.autoConnect = v == "1"
            "voice" -> prefs.welcomeVoice = v == "1"
            "prayerAlert" -> prefs.prayerAlert = v == "1"
            "speedAlert" -> prefs.speedAlert = v == "1"
            "limit" -> prefs.speedLimit = v.toIntOrNull() ?: 120
            "lat" -> v.toFloatOrNull()?.let { prefs.lat = it }
            "lon" -> v.toFloatOrNull()?.let { prefs.lon = it }
            "apiKey" -> prefs.apiKey = v
            "carName" -> prefs.carName = v
        }
    }

    @JavascriptInterface
    fun parking(): String {
        if (prefs.parkTime == 0L) return "null"
        return JSONObject().put("lat", prefs.parkLat.toDouble()).put("lon", prefs.parkLon.toDouble()).put("time", prefs.parkTime).toString()
    }

    @JavascriptInterface
    fun saveParking(lat: Double, lon: Double) {
        prefs.parkLat = lat.toFloat()
        prefs.parkLon = lon.toFloat()
        prefs.parkTime = System.currentTimeMillis()
    }

    @JavascriptInterface fun requestPerms() { act.runOnUiThread { act.requestPerms() } }
    @JavascriptInterface fun listen() { act.runOnUiThread { act.startSpeech("ai") } }
    @JavascriptInterface fun listenFor(target: String) { act.runOnUiThread { act.startSpeech(target) } }

    @JavascriptInterface
    fun appIcon(pkg: String): String {
        return try {
            val d = ctx.packageManager.getApplicationIcon(pkg)
            val size = 96
            val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            d.setBounds(0, 0, size, size)
            d.draw(c)
            val os = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os)
            android.util.Base64.encodeToString(os.toByteArray(), android.util.Base64.NO_WRAP)
        } catch (e: Exception) { "" }
    }

    // ───────── المساعد الذكي ─────────
    @JavascriptInterface
    fun ai(question: String) {
        Thread {
            val key = prefs.apiKey.trim()
            val reply = if (key.isEmpty()) {
                "أضف مفتاح API للمساعد من الإعدادات أولاً."
            } else {
                try {
                    val body = JSONObject()
                        .put("model", "claude-haiku-5-5")
                        .put("max_tokens", 500)
                        .put(
                            "system",
                            "أنت مساعد سيارة" + (if (prefs.carName.isNotBlank()) " (" + prefs.carName + ")" else " لهوندا أكورد موديل 2011") + ". جاوب بالعربية بلهجة بسيطة وقصيرة (٣ إلى ٥ جمل). " +
                                "اشرح أكواد الأعطال OBD2 واقترح الحلول من الأسهل للأصعب، ونبّه إذا كان العطل خطير."
                        )
                        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", question)))
                    val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 15000
                    c.readTimeout = 30000
                    c.setRequestProperty("content-type", "application/json")
                    c.setRequestProperty("x-api-key", key)
                    c.setRequestProperty("anthropic-version", "2023-06-01")
                    c.doOutput = true
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                    val code = c.responseCode
                    val stream = if (code in 200..299) c.inputStream else c.errorStream
                    val txt = stream.bufferedReader().use { it.readText() }
                    if (code !in 200..299) "تعذر الحصول على رد ($code). تأكد من المفتاح والإنترنت."
                    else JSONObject(txt).getJSONArray("content").getJSONObject(0).getString("text")
                } catch (e: Exception) {
                    "تعذر الاتصال بالإنترنت."
                }
            }
            act.js("window.onNative&&onNative('ai'," + JSONObject.quote(reply) + ")")
        }.start()
    }
}
