// Voice notes while recording (ports Link/VoiceNotes.swift; GitHub issue 1 of the iPhone app): the microphone is listened
// to and the speech is turned into text on the phone only; no audio is kept and nothing leaves the phone.  Each phrase
// gets the wall-clock time it began.
//
// Android: SpeechRecognizer.createOnDeviceSpeechRecognizer (API 31+), which never uses a server.  It recognises one
// utterance at a time ("piece"): partial results feed `onHeard`, the final result of a piece becomes one NotePhrase, and
// the next piece is started at once, as the iPhone app's SFSpeechRecognizer path does.  The recogniser gives no word
// times (the iPhone's gives them), so a phrase starts at the moment the recogniser reported the beginning of speech
// (onBeginningOfSpeech; the first partial result when that was not reported).  On Android 13 and newer the language
// pack of the recogniser is downloaded once when the phone does not have it yet (the iPhone does the same).

package io.github.zombu4.meter121.link

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import io.github.zombu4.meter121.kit.NotePhrase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.time.Instant
import java.util.Locale

class VoiceNotes(private val context: Context) {
    sealed class Failure(message: String) : Exception(message) {
        object MicDenied : Failure("Voice notes need the microphone: allow it in Settings › Apps › 121GW Companion › Permissions.")
        object NoRecognizer : Failure("Speech recognition is not available on this phone.")
        object NotOnDevice : Failure(
            "This phone cannot recognise speech on the phone itself in its language, and the app does not send your " +
                "voice anywhere: voice notes are not available.",
        )
        class Audio(why: String) : Failure("The microphone could not be started: $why")
    }

    var onPhrase: ((NotePhrase) -> Unit)? = null    // a finished phrase (main thread)
    var onHeard: ((String) -> Unit)? = null         // the words being heard now (main thread)
    var onStatus: ((String) -> Unit)? = null        // e.g. the one-time download of the language pack (main thread)
    var running = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var stopDone: (() -> Unit)? = null
    private var stopTimer: Runnable? = null
    private var pieceStart: Instant? = null          // wall clock of the current piece's beginning of speech
    private var pieceHeard = false                   // a partial result of the current piece arrived
    private var partial = ""                         // the latest partial text of the current piece
    private var quickErrors = 0                      // errors in a row without any speech (a recogniser that fails at once)
    private var lastStart = 0L

    private fun intent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, PAUSE_MILLIS)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, PAUSE_MILLIS)

    /** Checks the microphone permission (the page asks for it before, with an explanation); refused: nothing is recorded. */
    fun authorize() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw Failure.MicDenied
        }
    }

    /**
     * Starts listening.  Throws when the phone has no on-device recogniser for its language.  On Android 13 and newer a
     * missing language pack is downloaded first (status text meanwhile).
     */
    suspend fun start() {
        if (running) return
        authorize()
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) throw Failure.NotOnDevice
        val r = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } catch (e: Exception) {
            throw Failure.Audio(e.message ?: "no recogniser")
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) ensureLanguage(r)
        } catch (e: Throwable) {
            r.destroy()
            throw e
        }
        r.setRecognitionListener(listener)
        recognizer = r
        running = true
        quickErrors = 0
        beginPiece()
    }

    /** API 33+: the language pack the recogniser needs is installed, else downloaded once (up to 5 minutes). */
    private suspend fun ensureLanguage(r: SpeechRecognizer) {
        val tag = Locale.getDefault().toLanguageTag()
        val query = intent()
        suspend fun support(): RecognitionSupport {
            val d = CompletableDeferred<RecognitionSupport?>()
            r.checkRecognitionSupport(query, context.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(recognitionSupport: RecognitionSupport) { d.complete(recognitionSupport) }
                override fun onError(error: Int) { d.complete(null) }
            })
            return d.await() ?: throw Failure.NoRecognizer
        }
        fun has(list: List<String>) = list.any { it.equals(tag, ignoreCase = true) || it.substringBefore('-').equals(tag.substringBefore('-'), ignoreCase = true) }
        var s = support()
        if (has(s.installedOnDeviceLanguages)) return
        if (!has(s.supportedOnDeviceLanguages) && !has(s.pendingOnDeviceLanguages)) throw Failure.NotOnDevice
        onStatus?.invoke("Downloading the speech model for $tag (once)…")
        r.triggerModelDownload(query)
        val end = System.currentTimeMillis() + DOWNLOAD_WAIT_MILLIS
        while (System.currentTimeMillis() < end) {
            delay(2000)
            s = support()
            if (has(s.installedOnDeviceLanguages)) {
                onStatus?.invoke("")
                return
            }
        }
        onStatus?.invoke("")
        throw Failure.NotOnDevice
    }

    /** Stops listening; `done` runs on the main thread once the last text has arrived (or after stopWait). */
    fun stop(done: () -> Unit) {
        val r = recognizer
        if (!running || r == null) {
            done()
            return
        }
        running = false
        var called = false
        val once = {
            if (!called) {
                called = true
                stopTimer?.let { main.removeCallbacks(it) }
                stopTimer = null
                stopDone = null
                releaseRecognizer()
                done()
            }
        }
        if (pieceHeard || pieceStart != null) {
            // speech began in this piece (a partial result or onBeginningOfSpeech): its final text follows stopListening
            // (onResults / onError); waited for up to STOP_WAIT, as VoiceNotes.swift waits for the recogniser
            stopDone = once
            stopTimer = Runnable { once() }.also { main.postDelayed(it, (STOP_WAIT * 1000).toLong()) }
            r.stopListening()
        } else {
            r.cancel()
            once()
        }
    }

    private fun beginPiece() {
        val r = recognizer ?: return
        pieceStart = null
        pieceHeard = false
        partial = ""
        lastStart = System.currentTimeMillis()
        try {
            r.startListening(intent())
        } catch (e: Exception) {
            onStatus?.invoke("Voice notes stopped: ${e.message ?: "the recogniser did not start"}")
            running = false
            releaseRecognizer()
        }
    }

    /** Destroys the recogniser (it holds the microphone and a service connection) and forgets it. */
    private fun releaseRecognizer() {
        val r = recognizer ?: return
        recognizer = null
        try {
            r.destroy()
        } catch (_: Exception) {
            // already gone
        }
    }

    private fun finishPiece(text: String?) {
        val start = pieceStart ?: Instant.now()
        val t = text?.trim().orEmpty()
        if (t.isNotEmpty()) onPhrase?.invoke(NotePhrase(start, t))
        pieceStart = null
        pieceHeard = false
        partial = ""
        stopDone?.let { it(); return }
        if (running) main.post { if (running) beginPiece() }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {
            if (pieceStart == null) pieceStart = Instant.now()
        }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isEmpty()) return
            if (pieceStart == null) pieceStart = Instant.now()
            pieceHeard = true
            partial = text
            quickErrors = 0
            onHeard?.invoke(text)
        }

        override fun onResults(results: Bundle?) {
            quickErrors = 0
            finishPiece(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
        }

        override fun onError(error: Int) {
            // no match and silence are the normal end of a piece without speech: listen again
            val fatal = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            if (fatal) {
                running = false
                onStatus?.invoke(
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> Failure.MicDenied.message ?: ""
                        else -> Failure.NotOnDevice.message ?: ""
                    },
                )
                finishPiece(null)
                if (stopDone == null) releaseRecognizer()          // after a stop() the waiting once() destroys it
                return
            }
            val quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (!quiet && System.currentTimeMillis() - lastStart < 1000) quickErrors++ else quickErrors = 0
            if (quickErrors >= MAX_QUICK_ERRORS) {
                running = false
                onStatus?.invoke("Voice notes stopped: the speech recogniser keeps failing (error $error).")
                finishPiece(null)
                if (stopDone == null) releaseRecognizer()
                return
            }
            // a piece that ended with an error after words were heard keeps its last partial text as the phrase
            val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 400L else 0L
            val last = partial
            val start = pieceStart ?: Instant.now()
            if (last.isNotBlank()) onPhrase?.invoke(NotePhrase(start, last.trim()))
            pieceStart = null
            pieceHeard = false
            partial = ""
            stopDone?.let { it(); return }
            if (running) main.postDelayed({ if (running) beginPiece() }, delayMs)
        }
    }

    companion object {
        const val PAUSE_MILLIS = 1200L      // silence after speech that ends a piece (the iPhone app: 1.2 s)
        const val STOP_WAIT = 30.0          // seconds stop() waits at most for the last text
        private const val MAX_QUICK_ERRORS = 5
        private const val DOWNLOAD_WAIT_MILLIS = 300_000L
    }
}
