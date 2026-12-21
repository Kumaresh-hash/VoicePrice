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
import android.net.Uri
import android.text.InputType
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class Mode { NONE, ADD, UPDATE, DELETE, FIND }
    private enum class Step { NAME, PICK, PRICE, CONFIRM, AGAIN }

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

    private var tamil = false
    private var choices = listOf<Pair<String, Double>>()
    private lateinit var grid: TableLayout

    private fun refreshGrid() {
        if (!::grid.isInitialized) return
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                if (dbFile.exists()) runCatching { ProductRepo.all(dbFile) }.getOrDefault(emptyList()) else emptyList()
            }
            grid.removeAllViews()
            fun line(a: String, b: String, c: String, color: Int) = TableRow(this@MainActivity).apply {
                listOf(a, b, c).forEach { v ->
                    addView(TextView(context).apply {
                        text = v; textSize = 16f; setPadding(dp(8), dp(8), dp(8), dp(8))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(color); setStroke(1, Color.GRAY)
                        }
                        setTextColor(Color.BLACK)
                    }, TableRow.LayoutParams(TableRow.LayoutParams.WRAP_CONTENT, TableRow.LayoutParams.MATCH_PARENT))
                }
            }
            grid.addView(line("#", t("Product", "பொருள்"), t("Price", "விலை"), 0xFFC5CAE9.toInt()))
            rows.forEachIndexed { i, r -> grid.addView(line("${i + 1}", r.first, ProductRepo.fmt(r.second), Color.WHITE)) }
        }
    }

    private fun pickStep(found: List<Pair<String, Double>>) {
        choices = found; step = Step.PICK
        if (found.size == 1) {
            val (n, p) = found[0]
            say(t("Did you mean $n, price ${ProductRepo.fmt(p)}? Say yes or no.",
                "$n, விலை ${ProductRepo.fmt(p)}. இதுவா? ஆம் அல்லது இல்லை."))
        } else {
            val list = found.mapIndexed { i, r -> "${i + 1}. ${r.first}" }.joinToString(", ")
            say(t("Did you mean: $list? Say the number.", "இவற்றில் எது: $list? எண்ணைச் சொல்லுங்கள்."))
        }
    }

    private fun chosen(low: String): Pair<String, Double>? {
        choices.firstOrNull { it.first.equals(low.trim(), true) }?.let { return it }
        if (choices.size == 1) return if (isYes(low)) choices[0] else null
        val words = listOf(listOf("ஒன்று", "ஒண்ணு", "first"), listOf("இரண்டு", "ரெண்டு", "second"),
            listOf("மூன்று", "மூணு", "third"), listOf("நான்கு", "நாலு", "fourth"), listOf("ஐந்து", "அஞ்சு", "fifth"))
        val w = words.indexOfFirst { l -> l.any { low.contains(it) } }
        val i = if (w >= 0) w else (parsePrice(low)?.toInt() ?: 0) - 1
        return choices.getOrNull(i) ?: Fuzzy.matches(low, choices).singleOrNull()
    }

    private fun picked(r: Pair<String, Double>) {
        pName = r.first; oldPrice = r.second
        val old = ProductRepo.fmt(oldPrice)
        when (mode) {
            Mode.FIND -> finishFlow(t("$pName costs $old.", "$pName விலை $old ரூபாய்."))
            Mode.UPDATE -> {
                step = Step.PRICE
                pendingPrice?.let { priceStep(it) } ?: say(t("$pName costs $old. What is the new price?", "$pName புதிய விலை என்ன?"))
            }
            else -> {
                step = Step.CONFIRM
                say(t("Delete $pName, priced at $old? Say yes or no.", "$pName நீக்கவா? ஆம் அல்லது இல்லை."))
            }
        }
    }

    /** Offers close product names first, otherwise answers normally. */
    private fun suggest(question: String) {
        lifecycleScope.launch {
            val q = question.lowercase().trim().trimEnd('.', '?', '!')
            val many = withContext(Dispatchers.IO) {
                if (!dbFile.exists() || Regex("under|below|above|over|குறைவ|மேல்").containsMatchIn(q)) emptyList()
                else runCatching { Fuzzy.mentioned(q, ProductRepo.all(dbFile)) }.getOrDefault(emptyList())
            }
            if (many.size > 1) {
                val answer = many.joinToString(". ") {
                    t("${it.first} costs ${ProductRepo.fmt(it.second)}", "${it.first} விலை ${ProductRepo.fmt(it.second)} ரூபாய்")
                }
                tvAnswer.text = answer
                if (assistOn || cbSpeak.isChecked) tts.speak(answer, TextToSpeech.QUEUE_FLUSH, null, "ans")
                else setStatus("Ready.")
                return@launch
            }
            val found = withContext(Dispatchers.IO) {
                if (!dbFile.exists()) emptyList() else runCatching {
                    val rows = ProductRepo.all(dbFile)
                    val skip = setOf("price", "rate", "of", "what", "is", "the", "how", "much", "cost", "does", "for", "tell", "me", "find", "search",
                        "விலை", "என்ன", "எவ்வளவு", "பொருள்", "ரூபாய்")
                    val general = Regex("cheapest|highest|lowest|average|total|how many|list|all|under|below|above|over|குறைந்த|அதிக|மலிவ|மொத்த|சராசரி|எத்தனை|பட்டியல்")
                    if (general.containsMatchIn(q) || rows.any { q.contains(it.first.trim().lowercase()) }) emptyList()
                    else Fuzzy.matches(q.split(" ").filter { it !in skip }.joinToString(" "), rows)
                }.getOrDefault(emptyList())
            }
            if (found.isEmpty()) reply(question)
            else {
                val wasOn = assistOn
                startFlow(Mode.FIND, false)
                resumeAssist = wasOn
                pickStep(found)
            }
        }
    }

    private var resumeAssist = false
    private var pendingPrice: Double? = null
    private fun t(en: String, ta: String) = if (tamil) ta else en
    private val speechLocale get() = if (tamil) Locale("ta", "IN") else Locale("en", "IN")

    private fun applyLanguage() {
        if (tts.setLanguage(speechLocale) < TextToSpeech.LANG_AVAILABLE)
            setStatus("Voice not installed. Add it in phone Text-to-speech settings.")
    }

    // ---------- scan ----------
    private val photoUri: Uri by lazy {
        FileProvider.getUriForFile(this, "$packageName.files", File(cacheDir, "scan.jpg"))
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) readPhoto()
    }

    private fun readPhoto() {
        setStatus("Reading photo...")
        try {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                .process(InputImage.fromFilePath(this, photoUri))
                .addOnSuccessListener { result ->
                    val name = result.textBlocks.flatMap { it.lines }
                        .filter { l -> l.text.count { it.isLetter() } >= 3 && !l.text.contains("MRP", true) }
                        .maxByOrNull { it.boundingBox?.height() ?: 0 }?.text ?: ""
                    val price = Regex("(?i)(?:m\\.?r\\.?p|₹|\\brs\\b|price)[^0-9]{0,15}([0-9]+(?:\\.[0-9]{1,2})?)")
                        .find(result.text)?.groupValues?.get(1) ?: ""
                    confirmScan(tidy(name), price)
                }
                .addOnFailureListener { setStatus("Scan failed: ${it.message}") }
        } catch (e: Exception) { setStatus("Scan failed: ${e.message}") }
    }

    private fun confirmScan(name: String, price: String) {
        setStatus("Check the details, then save.")
        val n = EditText(this).apply { hint = "Product name"; setText(name) }
        val p = EditText(this).apply {
            hint = "Price"; setText(price)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0)
            addView(n); addView(p)
        }
        AlertDialog.Builder(this).setTitle("Scanned product").setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val nm = n.text.toString().trim()
                val pr = p.text.toString().toDoubleOrNull()
                if (nm.isEmpty() || pr == null) { confirmScan(nm, p.text.toString()); return@setPositiveButton }
                lifecycleScope.launch {
                    val msg = try {
                        withContext(Dispatchers.IO) {
                            val old = ProductRepo.find(dbFile, nm, false)
                            if (old == null) ProductRepo.add(dbFile, nm, pr) else ProductRepo.updatePrice(dbFile, old.first, pr)
                            "Saved $nm at ${ProductRepo.fmt(pr)}."
                        }
                    } catch (e: Exception) { "Save failed: ${e.message}" }
                    tvAnswer.text = msg; setStatus(msg); refreshGrid()
                    if (msg.startsWith("Saved")) {
                        val wasOn = assistOn
                        startFlow(Mode.ADD, false)
                        resumeAssist = wasOn
                        pName = nm; pPrice = pr; step = Step.AGAIN
                        sayAdded()
                    }
                }
            }.show()
    }

    // ---------- download Excel ----------
    private val saveExcel = registerForActivityResult(ActivityResultContracts.CreateDocument(
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { contentResolver.openOutputStream(uri, "wt")!!.use { XlsxExport.write(dbFile, it) } }
                "Excel file saved."
            } catch (e: Exception) { "Save failed: ${e.message}" }
            setStatus(msg)
        }
    }

    // ---------- spoken add / update / delete ----------
    private fun voiceCommand(q: String): Boolean {
        var s = q.lowercase().trim().trimEnd('.', '?', '!')
        val first = s.substringBefore(' ')
        val m = when {
            first == "add" || s.contains("சேர்") -> Mode.ADD
            first == "update" || first == "change" || s.contains("மாற்ற") -> Mode.UPDATE
            first == "delete" || first == "remove" || s.contains("நீக்க") || s.contains("நீக்கு") -> Mode.DELETE
            else -> return false
        }
        var price: Double? = null
        if (m != Mode.DELETE) {
            Regex("\\s(?:(?:at|to|for|price|விலை)\\s+(\\d+(?:\\.\\d+)?)(?:\\s*(?:rupees|rs|ரூபாய்))?|(\\d+(?:\\.\\d+)?)\\s*(?:rupees|rs|ரூபாய்))")
                .find(s)?.let {
                    price = it.groupValues[1].ifEmpty { it.groupValues[2] }.toDoubleOrNull()
                    s = s.removeRange(it.range)
                }
        }
        val filler = setOf("add", "update", "change", "delete", "remove", "the", "a", "new", "product", "price", "of", "பொருள்", "பொருளை", "விலை", "விலையை")
        fun skip(w: String) = w in filler || listOf("சேர்", "மாற்ற", "நீக்க", "நீக்கு").any { w.startsWith(it) }
        val rest = s.split(" ").filter { it.isNotBlank() }.dropWhile(::skip).dropLastWhile(::skip).joinToString(" ")
        val wasOn = assistOn
        startFlow(m)
        resumeAssist = wasOn
        pendingPrice = price
        if (rest.isNotEmpty()) handleFlowInput(rest)
        return true
    }

    private fun priceStep(p: Double) {
        pPrice = p; step = Step.CONFIRM
        val new = ProductRepo.fmt(p)
        say(if (mode == Mode.ADD) t("Add $pName at $new? Say yes or no.", "$pName, விலை $new, சேர்க்கவா? ஆம் அல்லது இல்லை.")
            else t("Change $pName from ${ProductRepo.fmt(oldPrice)} to $new? Say yes or no.", "$pName விலையை $new ஆக மாற்றவா? ஆம் அல்லது இல்லை."))
    }

    private fun answerFor(q: String): String {
        if (tamil) {
            val rows = ProductRepo.all(dbFile)
            val hit = rows.filter { q.contains(it.first.trim(), true) }
            val pick = when {
                hit.isNotEmpty() -> hit
                q.contains("குறைந்த") || q.contains("மலிவ") -> listOfNotNull(rows.minByOrNull { it.second })
                q.contains("அதிக") -> listOfNotNull(rows.maxByOrNull { it.second })
                else -> emptyList()
            }
            if (pick.isNotEmpty()) return pick.joinToString(", ") { "${it.first} விலை ${ProductRepo.fmt(it.second)} ரூபாய்" }
        }
        if (tamil) {
            val rows = ProductRepo.all(dbFile)
            val total = rows.sumOf { it.second }
            return when {
                q.contains("மொத்த") -> "மொத்த விலை ${ProductRepo.fmt(total)} ரூபாய்"
                q.contains("சராசரி") && rows.isNotEmpty() -> "சராசரி விலை ${ProductRepo.fmt(total / rows.size)} ரூபாய்"
                q.contains("எத்தனை") -> "${rows.size} பொருட்கள் உள்ளன"
                q.contains("பட்டியல்") -> rows.take(10).joinToString(", ") { "${it.first} ${ProductRepo.fmt(it.second)}" }
                else -> "மன்னிக்கவும், அந்தப் பொருள் கிடைக்கவில்லை."
            }
        }
        return PriceQA.answer(dbFile.path, q)
    }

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
                refreshGrid()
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

        tamil = getPreferences(MODE_PRIVATE).getBoolean("tamil", false)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                applyLanguage()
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
            text = t("Pick Excel file", "Excel கோப்பைத் தேர்வு செய்")
            setOnClickListener {
                pickFile.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            }
        }
        etQuestion = EditText(this).apply {
            hint = t("Type your question, e.g. price of apple", "உங்கள் கேள்வியை எழுதுங்கள்")
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { submitText(); true } else false
            }
        }
        val btnAsk = Button(this).apply { text = t("Ask", "கேள்"); setOnClickListener { submitText() } }
        val btnMic = Button(this).apply {
            text = t("Mic", "பேசு")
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
        cbSpeak = CheckBox(this).apply { text = t("Speak answers aloud", "பதிலை சத்தமாக சொல்"); isChecked = true }

        val homeColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40)
            val btnLang = Button(context).apply {
            text = t("தமிழில் பேச", "Switch to English")
            setOnClickListener {
                getPreferences(MODE_PRIVATE).edit().putBoolean("tamil", !tamil).apply()
                recreate()
            }
        }
        listOf(btnLang, btnPick, tvStatus, etQuestion, row, btnAssist, cbSpeak, tvHeard, tvAnswer).forEach {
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
            hint = t("Type your answer here", "பதிலை எழுதுங்கள்")
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { submitFlowText(); true } else false
            }
        }
        val btnSend = Button(this).apply { text = t("Send", "அனுப்பு"); setOnClickListener { submitFlowText() } }
        val btnFlowMic = Button(this).apply {
            text = t("Mic", "பேசு")
            setOnClickListener { tts.stop(); silentCount = 0; startListening() }
        }
        val flowRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnSend, LinearLayout.LayoutParams(0, wrap, 1f))
            addView(btnFlowMic, LinearLayout.LayoutParams(0, wrap, 1f))
        }
        val btnCancel = Button(this).apply { text = t("Cancel", "ரத்து"); setOnClickListener { finishFlow("Cancelled.") } }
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
            addView(frame, LinearLayout.LayoutParams(match, 0, 1f))
            grid = TableLayout(context).apply { setColumnStretchable(1, true); setColumnShrinkable(1, true) }
            addView(ScrollView(context).apply { addView(grid) }, LinearLayout.LayoutParams(match, 0, 1f))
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
            addView(menuItem("Scan") { goHome(); takePhoto.launch(photoUri) }, LinearLayout.LayoutParams(match, wrap))
            addView(menuItem("Download Excel") {
                goHome()
                if (dbFile.exists()) saveExcel.launch("products.xlsx") else setStatus("No data to download yet.")
            }, LinearLayout.LayoutParams(match, wrap))
            fun langLabel() = if (tamil) "Voice: தமிழ் (tap for English)" else "Voice: English (tap for Tamil)"
            lateinit var lang: TextView
            lang = menuItem(langLabel()) {
                goHome(); if (assistOn) stopAssist("", false)
                recognizer?.cancel(); listening = false
                tamil = !tamil
                getPreferences(MODE_PRIVATE).edit().putBoolean("tamil", tamil).apply()
                lang.text = langLabel(); applyLanguage(); recreate()
            }
            addView(lang, LinearLayout.LayoutParams(match, wrap))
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
        refreshGrid()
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
        refreshGrid()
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
        if (!voiceCommand(question)) suggest(question)
    }

    private fun reply(question: String) {
        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) {
                if (!dbFile.exists()) "Please load an Excel file first."
                else try { answerFor(question) }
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
        btnAssist.text = if (assistOn) t("Stop voice assist", "குரல் உதவியை நிறுத்து") else t("Start voice assist (hands-free)", "குரல் உதவியைத் தொடங்கு")
    }

    private fun startAssist() {
        if (!hasMic()) { pendingAssist = true; micPerm.launch(Manifest.permission.RECORD_AUDIO); return }
        assistOn = true
        updateAssistButton()
        setStatus("Voice assist on. Say \"stop\" to end.")
        tts.speak(t("Voice assist on.", "குரல் உதவி தொடங்கியது."), TextToSpeech.QUEUE_FLUSH, null, "hello")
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
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLocale.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, !tamil)
        }
        listening = true
        setStatus(t("Listening...", "கேட்கிறேன்..."))
        recognizer!!.startListening(i)
    }

    private fun freshRecognizer() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun sayAdded() {
        val msg = "Added $pName, price ${ProductRepo.fmt(pPrice)} rupees. " +
            "Do you want to add more products? Say yes to scan the next product, or no."
        tvPrompt.text = msg
        updateFlowInfo()
        tts.language = Locale("en", "IN")
        tts.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "flow")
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
            freshRecognizer()
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) { retryListen(); return }
            silentCount = 0
            if (mode != Mode.NONE) { handleFlowInput(text); return }
            val stopWords = Regex("^(stop|exit|quit|goodbye|stop listening|stop assistant|stop voice assist|நிறுத்து)$")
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
            freshRecognizer()
            retryListen()
        }
    }

    // =====================================================================
    //  Voice-guided flows: add / update / delete
    // =====================================================================
    private fun startFlow(m: Mode, askName: Boolean = true) {
        drawer.closeDrawer(GravityCompat.START)
        if (assistOn) stopAssist("", false)
        recognizer?.cancel(); listening = false
        handler.removeCallbacksAndMessages(null)
        tts.stop()

        resumeAssist = false; pendingPrice = null
        mode = m; step = Step.NAME; pName = ""; pPrice = 0.0; oldPrice = 0.0; tries = 0; silentCount = 0
        homePanel.visibility = View.GONE
        flowPanel.visibility = View.VISIBLE
        toolbar.title = when (m) {
            Mode.ADD -> "Add product"
            Mode.UPDATE -> "Update product"
            Mode.FIND -> "Find product"
            else -> "Delete product"
        }
        tvFlowHeard.text = ""
        updateFlowInfo()
        if (askName) say(nameQuestion())
    }

    private fun nameQuestion() = when (mode) {
        Mode.ADD -> t("Which product do you want to add?", "எந்த பொருளை சேர்க்க வேண்டும்?")
        Mode.UPDATE -> t("Which product do you want to update?", "எந்த பொருளை மாற்ற வேண்டும்?")
        else -> t("Which product do you want to delete?", "எந்த பொருளை நீக்க வேண்டும்?")
    }

    private fun verb() = when (mode) { Mode.ADD -> "add"; Mode.UPDATE -> "update"; else -> "delete" }

    private fun say(text: String) {
        tvPrompt.text = text
        updateFlowInfo()
        tts.language = speechLocale
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "flow")
    }

    private fun updateFlowInfo() {
        refreshGrid()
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
        tts.language = speechLocale
        if (resumeAssist) { resumeAssist = false; assistOn = true; updateAssistButton() }
        tvAnswer.text = msg
        setStatus(msg)
        tts.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "end")
    }

    private fun isYes(s: String) =
        Regex("\\b(yes|yeah|yep|yup|confirm|ok|okay|sure|correct|right|proceed)\\b").containsMatchIn(s) || listOf("ஆம்", "ஆமா", "சரி", "எஸ்").any { s.contains(it) }

    private fun isNo(s: String) =
        Regex("\\b(no|nope|nah|don't|dont|do not)\\b").containsMatchIn(s) || listOf("இல்லை", "வேண்டாம்", "நோ").any { s.contains(it) }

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

        if (Regex("\\b(cancel|stop|exit|quit)\\b").containsMatchIn(low) || low == "ரத்து" || low == "நிறுத்து") { finishFlow("Cancelled."); return }

        lifecycleScope.launch {
            when (step) {
                Step.NAME -> {
                    val name = tidy(text)
                    val found = try {
                        withContext(Dispatchers.IO) { ProductRepo.find(dbFile, name, false) }
                    } catch (e: Exception) { finishFlow("Sorry, ${e.message}"); return@launch }

                    when (mode) {
                        Mode.ADD -> {
                            if (found != null) {
                                say("${found.first} already exists at ${ProductRepo.fmt(found.second)}. " +
                                    "Say a different product name, or say cancel.")
                            } else {
                                pName = name; step = Step.PRICE
                                pendingPrice?.let { priceStep(it) } ?: say(t("What is the price of $pName?", "$pName விலை என்ன?"))
                            }
                        }
                        Mode.UPDATE, Mode.DELETE -> {
                            val near = if (found != null) emptyList() else withContext(Dispatchers.IO) {
                                Fuzzy.matches(name, ProductRepo.all(dbFile))
                            }
                            if (near.isNotEmpty()) pickStep(near)
                            else if (found == null) {
                                tries++
                                if (tries >= 3) finishFlow("I could not find that product. Cancelled.")
                                else say("I could not find $name. Say the product name again, or say cancel.")
                            } else {
                                picked(found)
                            }
                        }
                        else -> {}
                    }
                }

                Step.PICK -> {
                    val r = chosen(low)
                    when {
                        r != null -> picked(r)
                        isNo(low) && mode == Mode.FIND -> finishFlow(t("Okay, cancelled.", "ரத்து செய்யப்பட்டது."))
                        isNo(low) -> { step = Step.NAME; say(nameQuestion()) }
                        else -> pickStep(choices)
                    }
                }

                Step.PRICE -> {
                    val p = parsePrice(low)
                    if (p == null || p < 0) {
                        say(t("I did not catch a price. Please say or type a number.", "விலையை எண்ணாக சொல்லுங்கள்."))
                    } else {
                        priceStep(p)
                    }
                }

                Step.CONFIRM -> {
                    when {
                        isNo(low) -> finishFlow(t("Okay, cancelled.", "ரத்து செய்யப்பட்டது."))
                        isYes(low) -> {
                            val result = withContext(Dispatchers.IO) {
                                try {
                                    when (mode) {
                                        Mode.ADD -> { ProductRepo.add(dbFile, pName, pPrice); t("Added $pName at ${ProductRepo.fmt(pPrice)}.", "$pName சேர்க்கப்பட்டது.") }
                                        Mode.UPDATE -> { ProductRepo.updatePrice(dbFile, pName, pPrice); t("Updated $pName to ${ProductRepo.fmt(pPrice)}.", "$pName விலை மாற்றப்பட்டது.") }
                                        Mode.DELETE -> { ProductRepo.delete(dbFile, pName); t("Deleted $pName.", "$pName நீக்கப்பட்டது.") }
                                        else -> ""
                                    }
                                } catch (e: Exception) { "ERR:${e.message}" }
                            }
                            if (result.startsWith("ERR:")) {
                                finishFlow("Sorry, something went wrong: ${result.removePrefix("ERR:")}")
                            } else {
                                step = Step.AGAIN
                                if (mode == Mode.ADD) sayAdded()
                                else say(t("$result Do you want to ${verb()} another product? Say yes or no.", "$result வேறு பொருள் உள்ளதா? ஆம் அல்லது இல்லை."))
                            }
                        }
                        else -> say(t("Please say yes or no.", "ஆம் அல்லது இல்லை என்று சொல்லுங்கள்."))
                    }
                }

                Step.AGAIN -> {
                    when {
                        isYes(low) && mode == Mode.ADD -> {
                            goHome()
                            takePhoto.launch(photoUri)
                        }
                        isYes(low) -> {
                            step = Step.NAME; pName = ""; pPrice = 0.0; oldPrice = 0.0; tries = 0
                            say(nameQuestion())
                        }
                        isNo(low) -> finishFlow(t("Okay, done.", "முடிந்தது."))
                        else -> say(t("Please say yes or no.", "ஆம் அல்லது இல்லை என்று சொல்லுங்கள்."))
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
