package com.accord.carhub

import java.util.Calendar
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** حساب مواقيت الصلاة محلياً بدون إنترنت (فجر 18.2° والعشاء بعد المغرب بـ 90 دقيقة، العصر شافعي) */
object Prayer {
    data class Item(val name: String, val time: Calendar)

    private fun rad(d: Double) = Math.toRadians(d)
    private fun deg(r: Double) = Math.toDegrees(r)
    private fun fixAngle(a: Double): Double { var x = a % 360; if (x < 0) x += 360; return x }
    private fun fixHour(a: Double): Double { var x = a % 24; if (x < 0) x += 24; return x }

    private fun julian(y: Int, m: Int, d: Int): Double {
        var yy = y; var mm = m
        if (mm <= 2) { yy -= 1; mm += 12 }
        val a = Math.floor(yy / 100.0)
        val b = 2 - a + Math.floor(a / 4)
        return Math.floor(365.25 * (yy + 4716)) + Math.floor(30.6001 * (mm + 1)) + d + b - 1524.5
    }

    /** يرجع (الميلان الشمسي، معادلة الزمن) */
    private fun sun(jd: Double): Pair<Double, Double> {
        val d = jd - 2451545.0
        val g = fixAngle(357.529 + 0.98560028 * d)
        val q = fixAngle(280.459 + 0.98564736 * d)
        val l = fixAngle(q + 1.915 * sin(rad(g)) + 0.020 * sin(rad(2 * g)))
        val e = 23.439 - 0.00000036 * d
        val ra = fixHour(deg(atan2(cos(rad(e)) * sin(rad(l)), cos(rad(l)))) / 15)
        val eqt = q / 15 - ra
        val decl = deg(asin(sin(rad(e)) * sin(rad(l))))
        return Pair(decl, eqt)
    }

    fun times(day: Calendar, lat: Double, lon: Double): List<Item> {
        val tz = day.timeZone.getOffset(day.timeInMillis) / 3600000.0
        val jd = julian(day.get(Calendar.YEAR), day.get(Calendar.MONTH) + 1, day.get(Calendar.DAY_OF_MONTH)) - lon / (15 * 24)

        fun midDay(t: Double) = fixHour(12 - sun(jd + t).second)
        fun angleTime(angle: Double, t: Double, ccw: Boolean): Double {
            val decl = sun(jd + t).first
            val noon = midDay(t)
            val v = (-sin(rad(angle)) - sin(rad(decl)) * sin(rad(lat))) / (cos(rad(decl)) * cos(rad(lat)))
            val tt = deg(acos(v.coerceIn(-1.0, 1.0))) / 15
            return noon + if (ccw) -tt else tt
        }
        fun asrTime(t: Double): Double {
            val decl = sun(jd + t).first
            val ang = -deg(atan(1.0 / (1 + tan(rad(abs(lat - decl))))))
            return angleTime(ang, t, false)
        }

        val adj = tz - lon / 15
        val fajr = angleTime(18.2, 5.0 / 24, true) + adj
        val dhuhr = midDay(12.0 / 24) + adj + 1.0 / 60
        val asr = asrTime(13.0 / 24) + adj
        val maghrib = angleTime(0.833, 18.0 / 24, false) + adj
        val isha = maghrib + 1.5

        val mid = (day.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        fun at(h: Double) = (mid.clone() as Calendar).apply { timeInMillis = mid.timeInMillis + (h * 3600000).toLong() }

        return listOf(
            Item("الفجر", at(fajr)),
            Item("الظهر", at(dhuhr)),
            Item("العصر", at(asr)),
            Item("المغرب", at(maghrib)),
            Item("العشاء", at(isha))
        )
    }

    /** الصلاة القادمة (لو خلصت اليوم ترجع فجر بكرة) */
    fun next(lat: Double, lon: Double, now: Calendar = Calendar.getInstance()): Item {
        val today = times(now, lat, lon)
        today.firstOrNull { it.time.after(now) }?.let { return it }
        val tomorrow = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 1) }
        return times(tomorrow, lat, lon).first()
    }
}
