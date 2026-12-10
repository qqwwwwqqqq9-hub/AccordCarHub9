package com.accord.carhub

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.widget.FrameLayout
import android.webkit.ValueCallback
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

class MainActivity : Activity() {
    lateinit var web: WebView
    private var speechTarget: String = "ai"
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private lateinit var root: FrameLayout
    private val handler = Handler(Looper.getMainLooper())
    private val btTick = object : Runnable {
        override fun run() {
            try { Bt.refresh(this@MainActivity) } catch (_: Exception) { }
            handler.postDelayed(this, 3000)
        }
    }

    /** دقة العرض الحقيقية: الشاشة ترسم بنسبة من دقتها الأصلية ثم تُكبَّر (للتابلت الضعيف) */
    fun applyRes(pct: Int) {
        val q = pct.coerceIn(50, 100) / 100f
        runOnUiThread {
            try {
                val w = root.width
                val h = root.height
                if (q >= 0.999f) {
                    web.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                    web.scaleX = 1f
                    web.scaleY = 1f
                } else if (w > 0 && h > 0) {
                    web.layoutParams = FrameLayout.LayoutParams((w * q).toInt(), (h * q).toInt())
                    web.pivotX = 0f
                    web.pivotY = 0f
                    web.scaleX = 1f / q
                    web.scaleY = 1f / q
                }
            } catch (_: Exception) { }
        }
    }

    fun js(code: String) {
        web.post { web.evaluateJavascript(code, null) }
    }

    fun requestPerms() {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CALL_LOG
        )
        if (Build.VERSION.SDK_INT >= 31) {
            list += Manifest.permission.BLUETOOTH_CONNECT
            list += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(list.toTypedArray(), 11)
    }

    fun startSpeech(target: String = "ai") {
        speechTarget = target
        try {
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-AE")
            @Suppress("DEPRECATION")
            startActivityForResult(i, 21)
        } catch (e: Exception) {
            js("window.onNative&&onNative('ai'," + JSONObject.quote("الإدخال الصوتي غير متوفر على هذه الشاشة، اكتب سؤالك.") + ")")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 21 && resultCode == RESULT_OK) {
            val t = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (t != null) js("window.onNative&&onNative('speech'," + JSONObject.quote(t) + "," + JSONObject.quote(speechTarget) + ")")
        }
        if (requestCode == 31) {
            var res: Array<Uri>? = null
            if (resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                if (clip != null && clip.itemCount > 0) {
                    val list = ArrayList<Uri>()
                    for (n in 0 until clip.itemCount) list.add(clip.getItemAt(n).uri)
                    res = list.toTypedArray()
                } else if (data.data != null) {
                    res = arrayOf(data.data!!)
                }
            }
            fileCb?.onReceiveValue(res)
            fileCb = null
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startCarService()
        AutoConnect.run(this)
        Obd.start(this)
        js("location.reload()")
    }

    private fun startCarService() {
        try { ContextCompat.startForegroundService(this, Intent(this, CarService::class.java)) } catch (_: Exception) { }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#050B19"))
        root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#050B19"))
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) applyRes(Prefs(this).resPct)
        }

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.setGeolocationEnabled(true)
        s.allowFileAccess = false

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                callback.invoke(origin, true, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = filePathCallback
                return try {
                    val i = Intent(Intent.ACTION_GET_CONTENT)
                    i.addCategory(Intent.CATEGORY_OPENABLE)
                    i.type = "image/*"
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent.createChooser(i, "اختر صورة"), 31)
                    true
                } catch (e: Exception) {
                    fileCb?.onReceiveValue(null)
                    fileCb = null
                    false
                }
            }
        }
        web.addJavascriptInterface(Bridge(this), "Android")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        applyRes(Prefs(this).resPct)

        startCarService()
        requestPerms()
        handler.post(btTick)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("welcome", false)) js("window.showWelcome&&showWelcome()")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
