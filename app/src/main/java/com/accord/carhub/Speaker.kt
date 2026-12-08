package com.accord.carhub

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Calendar
import java.util.Locale

object Speaker {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    fun say(ctx: Context, text: String) {
        val app = ctx.applicationContext
        if (tts == null) {
            tts = TextToSpeech(app) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale("ar")
                    ready = true
                    pending?.let { tts?.speak(it, TextToSpeech.QUEUE_FLUSH, null, "p") }
                    pending = null
                }
            }
        }
        if (ready) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "s") else pending = text
    }
}

object Greeting {
    fun hello(name: String): String {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val g = when {
            h < 5 -> "مساء الخير"
            h < 12 -> "صباح الخير"
            h < 17 -> "طاب يومك"
            else -> "مساء الخير"
        }
        return if (name.isBlank()) g else "$g يا $name"
    }

    fun spoken(name: String) =
        "${hello(name)}، أهلاً بك في هوندا أكورد. نتمنى لك رحلة سعيدة وسلامة الوصول"
}
