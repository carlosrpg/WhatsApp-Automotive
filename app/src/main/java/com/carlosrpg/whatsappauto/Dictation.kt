package com.carlosrpg.whatsappauto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Speech to text. QuickSettings first: on this car its assistant holds the microphone and knows how to hear through
 * the car's own recorder. Without it, the system's speech recognizer.
 */
object Dictation {
    private const val TAG = "WaDictation"
    private const val QUICK_SETTINGS = "com.carlosrpg.cherry.quicksettings.voice"

    /** What was said, or null when nothing was heard. Throws [WaException] "no_voice" when nothing here can listen. */
    suspend fun listen(context: Context): String? {
        if (context.packageManager.resolveContentProvider(QUICK_SETTINGS, 0) != null) {
            try {
                val answer = withContext(Dispatchers.IO) { context.contentResolver.call(Uri.parse("content://$QUICK_SETTINGS"), "dictate", null, null) }
                if (answer?.getBoolean("ok") == true) return answer.getString("text")?.trim()?.ifEmpty { null }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "QuickSettings did not listen", e) // signed with another key, or it was killed
            }
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED || !SpeechRecognizer.isRecognitionAvailable(context)) {
            throw WaException("no_voice")
        }
        return recognize(context)
    }

    private suspend fun recognize(context: Context): String? = suspendCancellableCoroutine { cont ->
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        fun finish(text: String?) {
            recognizer.destroy()
            if (cont.isActive) cont.resume(text)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) = finish(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.ifEmpty { null })
            override fun onError(error: Int) {
                Log.w(TAG, "recognizer error $error")
                finish(null)
            }
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        cont.invokeOnCancellation { context.mainExecutor.execute { recognizer.destroy() } }
        recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
    }
}
