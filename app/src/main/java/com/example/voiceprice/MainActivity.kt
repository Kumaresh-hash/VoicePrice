package com.example.voiceprice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var tts: TextToSpeech
    private lateinit var tvStatus: TextView
    private lateinit var tvHeard: TextView
    private lateinit var tvAnswer: TextView
    private lateinit var etQuestion: EditText
    private lateinit var btnAssist: Button
    private lateinit var cbSpeak: CheckBox
    private lateinit var dbFile: File

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var assistOn = false
    private var listening = false
    private var pendingAssist = false

    // ---------- file picker ----------
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        tvStatus.text = "Loading..."
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)!!.use { ExcelLoader.load(it, dbFile) }
                }
                tvStatus.text = "File loaded. Type, tap Mic, or start Voice assist."
            } catch (e: Exception) { tvStatus.text = "Load failed: ${e.message}" }
        }
    }

    // ---------- microphone permission ----------
    private val micPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) { pendingAssist = false; tvStatus.text = "Microphone permission denied"; return@registerForActivityResult }
        if (pendingAssist) { pendingAssist = false; startAssist() } else startListening()
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dbFile = File(filesDir, "excel.db")

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale.getDefault()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { runOnUiThread { afterSpeaking() } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { runOnUiThread { afterSpeaking() } }
                })
            }
        }

        tvStatus = TextView(this).apply {
            text = if (dbFile.exists()) "Saved file ready. Type, tap Mic, or start Voice assist."
                   else "Pick an Excel (.xlsx) file"
        }
        tvHeard = TextView(this).apply { textSize = 16f }
        tvAnswer = TextView(this).apply { textSize = 20f }

        val btnPick = Button(this).apply {
            text = "Pick Excel file"
            setOnClickListener {
                pickFile.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            }
        }

        etQuestion = EditText(this).apply {
            hint = "Type your question, e.g. price of apple"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { submitText(); true } else false
            }
        }
        val btnAsk = Button(this).apply { text = "Ask"; setOnClickListener { submitText() } }
        val btnMic = Button(this).apply {
            text = "Mic"
            setOnClickListener { assistOn = false; updateAssistButton(); startListening() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnAsk, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnMic, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        btnAssist = Button(this).apply {
            setOnClickListener { if (assistOn) stopAssist("Voice assist stopped.", true) else startAssist() }
        }
        updateAssistButton()

        cbSpeak = CheckBox(this).apply { text = "Speak answers aloud"; isChecked = true }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40)
            listOf(btnPick, tvStatus, etQuestion, row, btnAssist, cbSpeak, tvHeard, tvAnswer).forEach {
                addView(it, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        })
    }

    // ---------- typed input ----------
    private fun submitText() {
        val q = etQuestion.text.toString().trim()
        if (q.isEmpty()) return
        etQuestion.setText("")
        ask(q)
    }

    // ---------- answering ----------
    private fun ask(question: String) {
        handler.removeCallbacksAndMessages(null)
        if (listening) { recognizer?.cancel(); listening = false }
        tvHeard.text = "You: $question"
        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) {
                if (!dbFile.exists()) "Please load an Excel file first."
                else try { PriceQA.answer(dbFile.path, question) }
                     catch (e: Exception) { "Sorry, something went wrong: ${e.message}" }
            }
            tvAnswer.text = answer
            if (assistOn || cbSpeak.isChecked) {
                tts.speak(answer, TextToSpeech.QUEUE_FLUSH, null, "ans")
            } else {
                tvStatus.text = "Ready."
            }
        }
    }

    private fun afterSpeaking() {
        if (assistOn) handler.postDelayed({ if (assistOn && !listening) startListening() }, 400)
        else tvStatus.text = "Ready."
    }

    // ---------- voice assist ----------
    private fun updateAssistButton() {
        btnAssist.text = if (assistOn) "Stop voice assist" else "Start voice assist (hands-free)"
    }

    private fun startAssist() {
        if (!hasMic()) { pendingAssist = true; micPerm.launch(Manifest.permission.RECORD_AUDIO); return }
        assistOn = true
        updateAssistButton()
        tvStatus.text = "Voice assist on. Say \"stop\" to end."
        tts.speak("Voice assist on. Ask about products and prices.", TextToSpeech.QUEUE_FLUSH, null, "hello")
    }

    private fun stopAssist(message: String, speak: Boolean) {
        assistOn = false
        listening = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.cancel()
        updateAssistButton()
        tvStatus.text = message
        if (speak) tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, "stop")
    }

    private fun startListening() {
        if (!hasMic()) { micPerm.launch(Manifest.permission.RECORD_AUDIO); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            assistOn = false; updateAssistButton()
            tvStatus.text = "No speech recognizer on this device. You can still type."
            return
        }
        if (listening) return
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(listener) }
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        listening = true
        tvStatus.text = "Listening..."
        recognizer!!.startListening(i)
    }

    private fun retryIfAssist() {
        if (assistOn) handler.postDelayed({ if (assistOn && !listening) startListening() }, 800)
        else tvStatus.text = "Ready."
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.let { tvHeard.text = "You: $it ..." }
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) { retryIfAssist(); return }
            val stopWords = Regex("^(stop|exit|quit|goodbye|stop listening|stop assistant|stop voice assist)$")
            if (assistOn && stopWords.matches(text.trim().lowercase())) {
                stopAssist("Voice assist stopped.", true); return
            }
            ask(text)
        }

        override fun onError(error: Int) {
            listening = false
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                stopAssist("Microphone permission is needed.", false); return
            }
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) recognizer?.cancel()
            retryIfAssist()
        }
    }

    override fun onStop() {
        super.onStop()
        if (assistOn) stopAssist("Voice assist paused.", false)   // mic can't run in background
        else { recognizer?.cancel(); listening = false }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        tts.shutdown()
        super.onDestroy()
    }
}
