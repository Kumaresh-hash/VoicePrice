package com.example.voiceprice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class Mode { NONE, ADD, UPDATE, DELETE }
    private enum class Step { NAME, PRICE, CONFIRM, AGAIN }

    private lateinit var tts: TextToSpeech
    private lateinit var dbFile: File
    private lateinit var drawer: DrawerLayout
    private lateinit var toolbar: Toolbar
    private lateinit var homePanel: View
    private lateinit var flowPanel: View

    // home panel views
    private lateinit var tvStatus: TextView
    private lateinit var tvHeard: TextView
    private lateinit var tvAnswer: TextView
    private lateinit var etQuestion: EditText
    private lateinit var btnAssist: Button
    private lateinit var cbSpeak: CheckBox

    // flow panel views
    private lateinit var tvFlowStatus: TextView
    private lateinit var tvPrompt: TextView
    private lateinit var tvFlowInfo: TextView
    private lateinit var tvFlowHeard: TextView
    private lateinit var etFlow: EditText

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var assistOn = false
    private var listening = false
    private var pendingAssist = false
    private var silentCount = 0

    // flow state
    private var mode = Mode.NONE
    private var step = Step.NAME
    private var pName = ""
    private var pPrice = 0.0
    private var oldPrice = 0.0
    private var tries = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun setStatus(s: String) { tvStatus.text = s; tvFlowStatus.text = s }

    // ---------- file picker ----------
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        setStatus("Loading...")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)!!.use { ExcelLoader.load(it, dbFile) }
                }
                setStatus("File loaded. Type, tap Mic, or start Voice assist.")
            } catch (e: Exception) { setStatus("Load failed: ${e.message}") }
        }
    }

    // ---------- microphone permission ----------
    private val micPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) { pendingAssist = false; setStatus("Microphone permission denied"); return@registerForActivityResult }
        if (pendingAssist) { pendingAssist = false; startAssist() } else startListening()
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // =====================================================================
    //  UI
    // =====================================================================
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

        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
        val match = LinearLayout.LayoutParams.MATCH_PARENT

        // ----- home panel -----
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
            setOnClickListener { tts.stop(); assistOn = false; updateAssistButton(); startListening() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnAsk, LinearLayout.LayoutParams(0, wrap, 1f))
            addView(btnMic, LinearLayout.LayoutParams(0, wrap, 1f))
        }
        btnAssist = Button(this).apply {
            setOnClickListener { if (assistOn) stopAssist("Voice assist stopped.", true) else startAssist() }
        }
        cbSpeak = CheckBox(this).apply { text = "Speak answers aloud"; isChecked = true }

        val homeColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40)
            listOf(btnPick, tvStatus, etQuestion, row, btnAssist, cbSpeak, tvHeard, tvAnswer).forEach {
                addView(it, LinearLayout.LayoutParams(match, wrap))
            }
        }
        homePanel = ScrollView(this).apply { addView(homeColumn) }

        // ----- flow panel (add / update / delete) -----
        tvFlowStatus = TextView(this)
        tvPrompt = TextView(this).apply { textSize = 22f; setPadding(0, 20, 0, 20) }
        tvFlowInfo = TextView(this).apply { textSize = 16f }
        tvFlowHeard = TextView(this).apply { textSize = 16f }
        etFlow = EditText(this).apply {
            hint = "Type your answer here"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { submitFlowText(); true } else false
            }
        }
        val btnSend = Button(this).apply { text = "Send"; setOnClickListener { submitFlowText() } }
        val btnFlowMic = Button(this).apply {
            text = "Mic"
            setOnClickListener { tts.stop(); silentCount = 0; startListening() }
        }
        val flowRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnSend, LinearLayout.LayoutParams(0, wrap, 1f))
            addView(btnFlowMic, LinearLayout.LayoutParams(0, wrap, 1f))
        }
        val btnCancel = Button(this).apply { text = "Cancel"; setOnClickListener { finishFlow("Cancelled.") } }
        val flowColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40)
            listOf(tvFlowStatus, tvPrompt, tvFlowInfo, etFlow, flowRow, btnCancel, tvFlowHeard).forEach {
                addView(it, LinearLayout.LayoutParams(match, wrap))
            }
        }
        flowPanel = ScrollView(this).apply { addView(flowColumn); visibility = View.GONE }

        // ----- toolbar + content -----
        toolbar = Toolbar(this).apply {
            title = "Voice Price"
            setTitleTextColor(Color.WHITE)
            setBackgroundColor(0xFF3F51B5.toInt())
        }
        val frame = FrameLayout(this).apply {
            addView(homePanel, FrameLayout.LayoutParams(match, match))
            addView(flowPanel, FrameLayout.LayoutParams(match, match))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(match, dp(56)))
            addView(frame, LinearLayout.LayoutParams(match, match))
        }

        // ----- side navigation drawer -----
        fun menuItem(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label; textSize = 18f
            setPadding(dp(24), dp(16), dp(24), dp(16))
            setOnClickListener { onClick() }
        }
        val drawerView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(TextView(context).apply {
                text = "Menu"; textSize = 22f; setTextColor(Color.WHITE)
                setBackgroundColor(0xFF3F51B5.toInt())
                setPadding(dp(24), dp(40), dp(24), dp(24))
            }, LinearLayout.LayoutParams(match, wrap))
            addView(menuItem("Ask prices") { goHome() }, LinearLayout.LayoutParams(match, wrap))
            addView(menuItem("Add product") { startFlow(Mode.ADD) }, LinearLayout.LayoutParams(match, wrap))
            addView(menuItem("Update product") { startFlow(Mode.UPDATE) }, LinearLayout.LayoutParams(match, wrap))
            addView(menuItem("Delete product") { startFlow(Mode.DELETE) }, LinearLayout.LayoutParams(match, wrap))
        }

        drawer = DrawerLayout(this).apply {
            addView(content, DrawerLayout.LayoutParams(match, match))
            addView(drawerView, DrawerLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.START
            })
        }
        val toggle = ActionBarDrawerToggle(this, drawer, toolbar, R.string.drawer_open, R.string.drawer_close)
        toggle.drawerArrowDrawable.color = Color.WHITE
        drawer.addDrawerListener(toggle)
        toggle.syncState()

        setContentView(drawer)
        updateAssistButton()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    drawer.isDrawerOpen(GravityCompat.START) -> drawer.closeDrawer(GravityCompat.START)
                    mode != Mode.NONE -> finishFlow("Cancelled.")
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })
    }

    private fun showHome() {
        homePanel.visibility = View.VISIBLE
        flowPanel.visibility = View.GONE
        toolbar.title = "Voice Price"
    }

    private fun goHome() {
        drawer.closeDrawer(GravityCompat.START)
        if (mode != Mode.NONE) {
            mode = Mode.NONE
            recognizer?.cancel(); listening = false
            handler.removeCallbacksAndMessages(null)
            tts.stop()
        }
        showHome()
    }

    // =====================================================================
    //  Home: typed question / assist
    // =====================================================================
    private fun submitText() {
        val q = etQuestion.text.toString().trim()
        if (q.isEmpty()) return
        etQuestion.setText("")
        ask(q)
    }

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
            if (assistOn || cbSpeak.isChecked) tts.speak(answer, TextToSpeech.QUEUE_FLUSH, null, "ans")
            else setStatus("Ready.")
        }
    }

    private fun afterSpeaking() {
        when {
            mode != Mode.NONE ->
                handler.postDelayed({ if (mode != Mode.NONE && !listening) startListening() }, 300)
            assistOn ->
                handler.postDelayed({ if (assistOn && !listening) startListening() }, 400)
            else -> setStatus("Ready.")
        }
    }

    private fun updateAssistButton() {
        btnAssist.text = if (assistOn) "Stop voice assist" else "Start voice assist (hands-free)"
    }

    private fun startAssist() {
        if (!hasMic()) { pendingAssist = true; micPerm.launch(Manifest.permission.RECORD_AUDIO); return }
        assistOn = true
        updateAssistButton()
        setStatus("Voice assist on. Say \"stop\" to end.")
        tts.speak("Voice assist on. Ask about products and prices.", TextToSpeech.QUEUE_FLUSH, null, "hello")
    }

    private fun stopAssist(message: String, speak: Boolean) {
        assistOn = false
        listening = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.cancel()
        updateAssistButton()
        setStatus(message)
        if (speak && message.isNotEmpty()) tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, "stop")
    }

    // =====================================================================
    //  Speech recognition (shared by home and flows)
    // =====================================================================
    private fun startListening() {
        if (!hasMic()) { micPerm.launch(Manifest.permission.RECORD_AUDIO); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            assistOn = false; updateAssistButton()
            setStatus("No speech recognizer on this device. You can still type.")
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
        setStatus("Listening...")
        recognizer!!.startListening(i)
    }

    private fun retryListen() {
        if (mode != Mode.NONE) {
            silentCount++
            if (silentCount > 4) { setStatus("Tap Mic to answer, or type."); return }
            handler.postDelayed({ if (mode != Mode.NONE && !listening) startListening() }, 800)
        } else if (assistOn) {
            handler.postDelayed({ if (assistOn && !listening) startListening() }, 800)
        } else setStatus("Ready.")
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let {
                if (mode != Mode.NONE) tvFlowHeard.text = "You: $it ..." else tvHeard.text = "You: $it ..."
            }
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) { retryListen(); return }
            silentCount = 0
            if (mode != Mode.NONE) { handleFlowInput(text); return }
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
            retryListen()
        }
    }

    // =====================================================================
    //  Voice-guided flows: add / update / delete
    // =====================================================================
    private fun startFlow(m: Mode) {
        drawer.closeDrawer(GravityCompat.START)
        if (assistOn) stopAssist("", false)
        recognizer?.cancel(); listening = false
        handler.removeCallbacksAndMessages(null)
        tts.stop()

        mode = m; step = Step.NAME; pName = ""; pPrice = 0.0; oldPrice = 0.0; tries = 0; silentCount = 0
        homePanel.visibility = View.GONE
        flowPanel.visibility = View.VISIBLE
        toolbar.title = when (m) {
            Mode.ADD -> "Add product"
            Mode.UPDATE -> "Update product"
            else -> "Delete product"
        }
        tvFlowHeard.text = ""
        updateFlowInfo()
        say(nameQuestion())
    }

    private fun nameQuestion() = when (mode) {
        Mode.ADD -> "Which product do you want to add?"
        Mode.UPDATE -> "Which product do you want to update?"
        else -> "Which product do you want to delete?"
    }

    private fun verb() = when (mode) { Mode.ADD -> "add"; Mode.UPDATE -> "update"; else -> "delete" }

    private fun say(text: String) {
        tvPrompt.text = text
        updateFlowInfo()
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "flow")
    }

    private fun updateFlowInfo() {
        val sb = StringBuilder()
        if (pName.isNotEmpty()) sb.append("Product: ").append(pName).append("\n")
        if (mode == Mode.UPDATE && pName.isNotEmpty()) sb.append("Current price: ").append(ProductRepo.fmt(oldPrice)).append("\n")
        if (step == Step.CONFIRM && mode != Mode.DELETE) sb.append("Price: ").append(ProductRepo.fmt(pPrice))
        tvFlowInfo.text = sb.toString()
    }

    private fun submitFlowText() {
        val t = etFlow.text.toString().trim()
        if (t.isEmpty()) return
        etFlow.setText("")
        tts.stop()
        handleFlowInput(t)
    }

    private fun finishFlow(msg: String) {
        mode = Mode.NONE
        recognizer?.cancel(); listening = false
        handler.removeCallbacksAndMessages(null)
        showHome()
        tvAnswer.text = msg
        setStatus(msg)
        tts.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "end")
    }

    private fun isYes(s: String) =
        Regex("\\b(yes|yeah|yep|yup|confirm|ok|okay|sure|correct|right|proceed)\\b").containsMatchIn(s)

    private fun isNo(s: String) =
        Regex("\\b(no|nope|nah|don't|dont|do not)\\b").containsMatchIn(s)

    private fun tidy(s: String) =
        s.trim().trimEnd('.', ',', '!', '?').replace(Regex("\\s+"), " ")
            .split(" ").joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

    private val small = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6,
        "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
        "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17,
        "eighteen" to 18, "nineteen" to 19
    )
    private val tensMap = mapOf(
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
        "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90
    )

    private fun parsePrice(text: String): Double? {
        val t = text.lowercase().replace(",", "")
        Regex("\\d+(\\.\\d+)?").find(t)?.let { return it.value.toDoubleOrNull() }
        var total = 0
        var cur = 0
        var found = false
        for (w in t.split(Regex("[^a-z]+"))) {
            when {
                small.containsKey(w) -> { cur += small[w]!!; found = true }
                tensMap.containsKey(w) -> { cur += tensMap[w]!!; found = true }
                w == "hundred" -> { cur = (if (cur == 0) 1 else cur) * 100; found = true }
                w == "thousand" -> { total += (if (cur == 0) 1 else cur) * 1000; cur = 0; found = true }
            }
        }
        return if (found) (total + cur).toDouble() else null
    }

    private fun handleFlowInput(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() || mode == Mode.NONE) return
        if (listening) { recognizer?.cancel(); listening = false }
        handler.removeCallbacksAndMessages(null)
        tvFlowHeard.text = "You: $text"
        val low = text.lowercase()

        if (Regex("\\b(cancel|stop|exit|quit)\\b").containsMatchIn(low)) { finishFlow("Cancelled."); return }

        lifecycleScope.launch {
            when (step) {
                Step.NAME -> {
                    val name = tidy(text)
                    val found = try {
                        withContext(Dispatchers.IO) { ProductRepo.find(dbFile, name, mode != Mode.ADD) }
                    } catch (e: Exception) { finishFlow("Sorry, ${e.message}"); return@launch }

                    when (mode) {
                        Mode.ADD -> {
                            if (found != null) {
                                say("${found.first} already exists at ${ProductRepo.fmt(found.second)}. " +
                                    "Say a different product name, or say cancel.")
                            } else {
                                pName = name; step = Step.PRICE
                                say("What is the price of $pName?")
                            }
                        }
                        Mode.UPDATE, Mode.DELETE -> {
                            if (found == null) {
                                tries++
                                if (tries >= 3) finishFlow("I could not find that product. Cancelled.")
                                else say("I could not find $name. Say the product name again, or say cancel.")
                            } else {
                                pName = found.first; oldPrice = found.second
                                if (mode == Mode.UPDATE) {
                                    step = Step.PRICE
                                    say("$pName currently costs ${ProductRepo.fmt(oldPrice)}. What is the new price?")
                                } else {
                                    step = Step.CONFIRM
                                    say("Delete $pName, priced at ${ProductRepo.fmt(oldPrice)}? Say yes or no.")
                                }
                            }
                        }
                        else -> {}
                    }
                }

                Step.PRICE -> {
                    val p = parsePrice(low)
                    if (p == null || p < 0) {
                        say("I did not catch a price. Please say or type a number.")
                    } else {
                        pPrice = p; step = Step.CONFIRM
                        say(
                            if (mode == Mode.ADD) "Add $pName at ${ProductRepo.fmt(p)}? Say yes or no."
                            else "Change $pName from ${ProductRepo.fmt(oldPrice)} to ${ProductRepo.fmt(p)}? Say yes or no."
                        )
                    }
                }

                Step.CONFIRM -> {
                    when {
                        isNo(low) -> finishFlow("Okay, cancelled.")
                        isYes(low) -> {
                            val result = withContext(Dispatchers.IO) {
                                try {
                                    when (mode) {
                                        Mode.ADD -> { ProductRepo.add(dbFile, pName, pPrice); "Added $pName at ${ProductRepo.fmt(pPrice)}." }
                                        Mode.UPDATE -> { ProductRepo.updatePrice(dbFile, pName, pPrice); "Updated $pName to ${ProductRepo.fmt(pPrice)}." }
                                        Mode.DELETE -> { ProductRepo.delete(dbFile, pName); "Deleted $pName." }
                                        else -> ""
                                    }
                                } catch (e: Exception) { "ERR:${e.message}" }
                            }
                            if (result.startsWith("ERR:")) {
                                finishFlow("Sorry, something went wrong: ${result.removePrefix("ERR:")}")
                            } else {
                                step = Step.AGAIN
                                say("$result Do you want to ${verb()} another product? Say yes or no.")
                            }
                        }
                        else -> say("Please say yes or no.")
                    }
                }

                Step.AGAIN -> {
                    when {
                        isYes(low) -> {
                            step = Step.NAME; pName = ""; pPrice = 0.0; oldPrice = 0.0; tries = 0
                            say(nameQuestion())
                        }
                        isNo(low) -> finishFlow("Okay, done.")
                        else -> say("Please say yes or no.")
                    }
                }
            }
        }
    }

    // =====================================================================
    override fun onStop() {
        super.onStop()
        if (assistOn) stopAssist("Voice assist paused.", false)
        else { recognizer?.cancel(); listening = false }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        tts.shutdown()
        super.onDestroy()
    }
}
