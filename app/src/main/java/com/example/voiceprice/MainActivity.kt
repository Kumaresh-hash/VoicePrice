package com.example.voiceprice

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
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
    private lateinit var dbFile: File

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        tvStatus.text = "Loading..."
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)!!.use { ExcelLoader.load(it, dbFile) }
                }
                tvStatus.text = "File loaded. Tap Speak and ask."
            } catch (e: Exception) { tvStatus.text = "Load failed: ${e.message}" }
        }
    }

    private val speech = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { ask(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dbFile = File(filesDir, "excel.db")
        tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts.language = Locale.getDefault() }

        tvStatus = TextView(this).apply {
            text = if (dbFile.exists()) "Saved file ready. Tap Speak and ask." else "Pick an Excel (.xlsx) file"
        }
        tvHeard = TextView(this).apply { textSize = 16f }
        tvAnswer = TextView(this).apply { textSize = 20f }

        val btnPick = Button(this).apply {
            text = "Pick Excel file"
            setOnClickListener {
                pickFile.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            }
        }
        val btnSpeak = Button(this).apply {
            text = "Speak"
            setOnClickListener {
                val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
                try { speech.launch(i) } catch (e: ActivityNotFoundException) {
                    tvStatus.text = "No speech recognizer on this device"
                }
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40)
            listOf(btnPick, tvStatus, btnSpeak, tvHeard, tvAnswer).forEach {
                addView(it, LinearLayout.LayoutParams(MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        })
    }

    private fun ask(question: String) {
        tvHeard.text = "You: $question"
        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) {
                if (!dbFile.exists()) "Please load an Excel file first."
                else try { PriceQA.answer(dbFile.path, question) }
                     catch (e: Exception) { "Sorry, something went wrong: ${e.message}" }
            }
            tvAnswer.text = answer
            tts.speak(answer, TextToSpeech.QUEUE_FLUSH, null, "ans")
        }
    }

    override fun onDestroy() { tts.shutdown(); super.onDestroy() }
}
