package com.accord.carhub

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        try { ContextCompat.startForegroundService(ctx, Intent(ctx, CarService::class.java)) } catch (_: Exception) { }
    }
}

/**
 * خدمة تشتغل في الخلفية:
 *  - تفتح التطبيق تلقائياً عند تشغيل الشاشة / السيارة
 *  - تتصل بالجوال تلقائياً
 *  - تنبّه للصلاة وللسرعة
 *  - تحفظ موقع الوقوف عند إطفاء الشاشة
 */
class CarService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var lastOpen = 0L
    private var lastSpeedAlert = 0L
    private lateinit var prefs: Prefs

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT,
                Intent.ACTION_POWER_CONNECTED -> onCarOn()
                Intent.ACTION_SCREEN_OFF -> saveParking()
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> Bt.refresh(c)
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            try { tick() } catch (_: Exception) { }
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createChannels()
        try {
            startForeground(1, baseNotification())
        } catch (_: Exception) { stopSelf(); return }

        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, rx, f, ContextCompat.RECEIVER_EXPORTED)
        handler.post(ticker)
        Obd.start(this)
        // أول تشغيل للخدمة = السيارة اشتغلت
        onCarOn()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(rx) } catch (_: Exception) { }
        super.onDestroy()
    }

    private fun onCarOn() {
        val now = System.currentTimeMillis()
        if (now - lastOpen < 20000) return
        lastOpen = now
        AutoConnect.run(this)
        Obd.start(this)
        if (prefs.autoOpen) launchApp()
    }

    private fun launchApp() {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            putExtra("welcome", true)
        }
        try {
            if (Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(this)) startActivity(i)
        } catch (_: Exception) { }
        // بديل: إشعار بملء الشاشة (يشتغل لو ما انمنح إذن العرض فوق التطبيقات)
        val pi = PendingIntent.getActivity(this, 7, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, "launch")
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setContentTitle("هوندا أكورد")
            .setContentText("حياك الله، اضغط لفتح التطبيق")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(2, n)
    }

    private fun tick() {
        // تنبيه الصلاة
        if (prefs.prayerAlert) {
            val now = Calendar.getInstance()
            val times = Prayer.times(now, prefs.lat.toDouble(), prefs.lon.toDouble())
            val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
            for (p in times) {
                val diff = now.timeInMillis - p.time.timeInMillis
                val id = day + p.name
                if (diff in 0..60000 && prefs.lastPrayerFired != id) {
                    prefs.lastPrayerFired = id
                    Speaker.say(this, "حان الآن موعد أذان ${p.name}")
                }
            }
        }
        // تنبيه السرعة
        val d = Store.obd
        if (prefs.speedAlert && d.live && d.speed > prefs.speedLimit &&
            System.currentTimeMillis() - lastSpeedAlert > 30000
        ) {
            lastSpeedAlert = System.currentTimeMillis()
            Speaker.say(this, "تنبيه، تجاوزت السرعة المحددة")
        }
    }

    @SuppressLint("MissingPermission")
    private fun saveParking() {
        try {
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager
            var best: Location? = null
            for (p in lm.getProviders(true)) {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            }
            best?.let {
                prefs.parkLat = it.latitude.toFloat()
                prefs.parkLon = it.longitude.toFloat()
                prefs.parkTime = System.currentTimeMillis()
            }
        } catch (_: Exception) { }
    }

    private fun createChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("car", "خدمة السيارة", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel("launch", "فتح التطبيق", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun baseNotification(): Notification =
        NotificationCompat.Builder(this, "car")
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setContentTitle("هوندا أكورد")
            .setContentText("الخدمة شغّالة")
            .setOngoing(true)
            .build()
}
