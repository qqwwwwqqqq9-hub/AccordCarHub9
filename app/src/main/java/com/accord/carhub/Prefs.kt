package com.accord.carhub

import android.content.Context
import android.content.SharedPreferences
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

private class SP<T : Any>(
    private val sp: SharedPreferences,
    private val key: String,
    private val def: T
) : ReadWriteProperty<Any?, T> {
    @Suppress("UNCHECKED_CAST")
    override fun getValue(thisRef: Any?, property: KProperty<*>): T = when (def) {
        is Boolean -> sp.getBoolean(key, def) as T
        is Int -> sp.getInt(key, def) as T
        is Long -> sp.getLong(key, def) as T
        is Float -> sp.getFloat(key, def) as T
        else -> (sp.getString(key, def as String) ?: def) as T
    }

    override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
        val e = sp.edit()
        when (value) {
            is Boolean -> e.putBoolean(key, value)
            is Int -> e.putInt(key, value)
            is Long -> e.putLong(key, value)
            is Float -> e.putFloat(key, value)
            else -> e.putString(key, value as String)
        }
        e.apply()
    }
}

/** كل إعدادات التطبيق تنحفظ هنا */
class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("carhub", Context.MODE_PRIVATE)

    var userName: String by SP(sp, "name", "")
    var deviceAddr: String by SP(sp, "dev_addr", "")
    var deviceName: String by SP(sp, "dev_name", "")
    var obdAddr: String by SP(sp, "obd_addr", "")
    var obdName: String by SP(sp, "obd_name", "")
    var screenAddr: String by SP(sp, "screen_addr", "")
    var screenName: String by SP(sp, "screen_name", "")
    var obdOn: Boolean by SP(sp, "obd_on", true)
    var screenAddr: String by SP(sp, "screen_addr", "")
    var screenName: String by SP(sp, "screen_name", "")
    var obdOn: Boolean by SP(sp, "obd_on", true)
    var screenAddr: String by SP(sp, "screen_addr", "")
    var screenName: String by SP(sp, "screen_name", "")
    var obdOn: Boolean by SP(sp, "obd_on", true)
    var obdOn: Boolean by SP(sp, "obd_on", true)

    var autoConnect: Boolean by SP(sp, "auto_connect", true)
    var autoOpen: Boolean by SP(sp, "auto_open", true)
    var welcomeVoice: Boolean by SP(sp, "welcome_voice", true)
    var prayerAlert: Boolean by SP(sp, "prayer_alert", true)
    var speedAlert: Boolean by SP(sp, "speed_alert", false)
    var speedLimit: Int by SP(sp, "speed_limit", 120)
    var nightMode: Boolean by SP(sp, "night_mode", false)
    var demo: Boolean by SP(sp, "demo", true)

    var odometer: Int by SP(sp, "odometer", 245780)
    var lastServiceKm: Int by SP(sp, "last_service", 245000)
    var serviceInterval: Int by SP(sp, "service_interval", 5000)

    var lat: Float by SP(sp, "lat", 25.2048f)
    var lon: Float by SP(sp, "lon", 55.2708f)
    var placeName: String by SP(sp, "place", "دبي")

    var parkLat: Float by SP(sp, "park_lat", 0f)
    var parkLon: Float by SP(sp, "park_lon", 0f)
    var parkTime: Long by SP(sp, "park_time", 0L)

    var apiKey: String by SP(sp, "api_key", "")
    var lastPrayerFired: String by SP(sp, "last_prayer_fired", "")

    fun clear() { sp.edit().clear().apply() }
}
