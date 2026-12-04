package com.tsc.flashcard

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tsc.flashcard.data.CardRepository
import com.tsc.flashcard.data.FlashCard
import com.tsc.flashcard.databinding.ActivityMainBinding
import com.tsc.flashcard.util.ChineseTokenizer
import com.tsc.flashcard.util.XlsxHelper
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: CardRepository
    private lateinit var tokenizer: ChineseTokenizer
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var allCards = mutableListOf<FlashCard>()
    private var filteredCards = mutableListOf<FlashCard>()
    private var currentIndex = 0
    private var isAnswerVisible = false

    // Filter state (empty = all selected)
    private val selectedParts = mutableSetOf<Int>()
    private val selectedLevels = mutableSetOf<Int>()
    private var shuffleEnabled = false

    // Tapped word history for current card
    private val cardClickedWords = LinkedHashSet<String>()
    private var highlightedWord: String = ""

    // Preferences
    private val prefs by lazy { getSharedPreferences("tsc_prefs", Context.MODE_PRIVATE) }
    private var fontSizeSp = 19f
    private var fontFamilyIdx = 0 // 0=Sans, 1=Serif, 2=Mono
    private var fontBold = false
    private var ttsRate = 0.9f
    private var pendingImportReplace = true

    private val importXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) importExcelFromUri(uri, replace = pendingImportReplace)
    }

    private val exportXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri: Uri? ->
        if (uri != null) exportExcelToUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = CardRepository(this)
        tokenizer = ChineseTokenizer(this)
        tts = TextToSpeech(this, this)

        loadSettings()
        allCards = repository.loadCards()
        applyPaneWeightsFromPrefs()
        setupDragDividers()
        setupListeners()
        applyFontSettings()
        applyFilters(resetIndex = true)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
            ttsReady = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED)
            tts?.setSpeechRate(ttsRate)
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun loadSettings() {
        fontSizeSp = prefs.getFloat("font_size", 19f)
        fontFamilyIdx = prefs.getInt("font_family", 0)
        fontBold = prefs.getBoolean("font_bold", false)
        ttsRate = prefs.getFloat("tts_rate", 0.9f)
    }

    private fun setupListeners() {
        // Level Up / Down
        binding.btnLevelUp.setOnClickListener { changeCurrentLevel(+1) }
        binding.btnLevelDown.setOnClickListener { changeCurrentLevel(-1) }
        binding.tvLevelBadge.setOnClickListener { showQuickLevelDialog() }

        // Top controls
        binding.btnFilter.setOnClickListener { showFilterDialog() }
        binding.btnFont.setOnClickListener { showFontDialog() }
        binding.btnMenu.setOnClickListener { showMainMenuDialog() }

        // Answer tap-to-reveal (Pane 3)
        binding.answerMask.setOnClickListener { revealAnswer() }
        binding.btnToggleAnswer.setOnClickListener {
            if (isAnswerVisible) hideAnswer() else revealAnswer()
        }

        // TTS buttons
        binding.btnTtsQuestion.setOnClickListener {
            currentCard()?.let { speakChinese(it.question) }
        }
        binding.btnTtsAnswer.setOnClickListener {
            currentCard()?.let { speakChinese(it.answer) }
        }

        // Pane 4: Gemini word search, Full answer search, Prev / Next
        binding.btnGeminiWord.setOnClickListener {
            val word = binding.etSelectedWord.text.toString().trim()
            if (word.isEmpty()) {
                Toast.makeText(this, "먼저 문제나 답안에서 단어를 터치하거나 입력하세요.", Toast.LENGTH_SHORT).show()
            } else {
                launchGeminiSearch("$word 병음 뜻 예문")
            }
        }
        binding.btnGeminiFull.setOnClickListener {
            val card = currentCard()
            if (card == null) {
                Toast.makeText(this, "표시할 답안이 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                launchGeminiSearch("${card.answer} 병음 뜻 예문")
            }
        }
        binding.btnPrev.setOnClickListener { moveCard(-1) }
        binding.btnNext.setOnClickListener { moveCard(+1) }
    }

    private fun currentCard(): FlashCard? {
        return filteredCards.getOrNull(currentIndex)
    }

    private fun moveCard(delta: Int) {
        if (filteredCards.isEmpty()) return
        tts?.stop()
        currentIndex = (currentIndex + delta + filteredCards.size) % filteredCards.size
        renderCurrentCard()
    }

    private fun changeCurrentLevel(delta: Int) {
        val card = currentCard() ?: return
        val newLevel = (card.level + delta).coerceIn(1, 4)
        if (newLevel != card.level) {
            card.level = newLevel
            repository.saveCards(allCards)
            updateLevelBadge(card.level)
            Toast.makeText(this, "레벨이 ${card.levelLabel()}(으)로 변경되었습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showQuickLevelDialog() {
        val card = currentCard() ?: return
        val levels = arrayOf("L1 (처음/미암기)", "L2 (조금 암기)", "L3 (대부분 암기)", "L4 (완벽 암기)")
        AlertDialog.Builder(this)
            .setTitle("레벨 직접 선택 (현재: ${card.levelLabel()})")
            .setSingleChoiceItems(levels, card.level - 1) { dialog, which ->
                card.level = which + 1
                repository.saveCards(allCards)
                updateLevelBadge(card.level)
                dialog.dismiss()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun updateLevelBadge(level: Int) {
        binding.tvLevelBadge.text = "L$level"
        val colorRes = when (level) {
            1 -> R.color.level_l1
            2 -> R.color.level_l2
            3 -> R.color.level_l3
            else -> R.color.level_l4
        }
        val bg = binding.tvLevelBadge.background as? GradientDrawable
        bg?.setColor(ContextCompat.getColor(this, colorRes))
    }

    private fun renderCurrentCard() {
        cardClickedWords.clear()
        highlightedWord = ""
        binding.etSelectedWord.setText("")
        rebuildWordChips()

        val card = currentCard()
        if (card == null) {
            binding.tvPartInfo.text = "조건에 맞는 문제 없음"
            binding.tvProgress.text = "0 / 0"
            updateLevelBadge(1)
            binding.tvQuestion.text = "필터 조건에 해당하는 문항이 없습니다. 상단 [필터]에서 Part나 Level을 다시 선택해 주세요."
            binding.tvAnswer.text = ""
            hideAnswer()
            return
        }

        binding.tvPartInfo.text = "Part ${card.part} · No. ${card.no}"
        binding.tvProgress.text = "${currentIndex + 1} / ${filteredCards.size}"
        updateLevelBadge(card.level)

        setClickableChineseText(binding.tvQuestion, card.question)
        setClickableChineseText(binding.tvAnswer, card.answer)

        // Always start with answer hidden until Pane 3 is tapped once
        hideAnswer()
    }

    private fun revealAnswer() {
        isAnswerVisible = true
        binding.answerMask.visibility = View.GONE
        binding.scrollAnswer.visibility = View.VISIBLE
        binding.btnToggleAnswer.text = "숨기기"
    }

    private fun hideAnswer() {
        isAnswerVisible = false
        binding.answerMask.visibility = View.VISIBLE
        binding.scrollAnswer.visibility = View.GONE
        binding.btnToggleAnswer.text = "보기"
    }

    private fun setClickableChineseText(tv: TextView, text: String) {
        val tokens = tokenizer.tokenize(text)
        val ssb = SpannableStringBuilder(text)
        val highlightColor = ContextCompat.getColor(this, R.color.highlight_word)

        for (tok in tokens) {
            if (!tok.isClickable) continue
            val word = tok.text
            if (word == highlightedWord) {
                ssb.setSpan(
                    BackgroundColorSpan(highlightColor),
                    tok.start,
                    tok.end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            ssb.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        onWordTapped(word)
                    }

                    override fun updateDrawState(ds: TextPaint) {
                        ds.isUnderlineText = false
                        ds.color = ContextCompat.getColor(this@MainActivity, R.color.text_primary)
                    }
                },
                tok.start,
                tok.end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        tv.text = ssb
        tv.movementMethod = LinkMovementMethod.getInstance()
        tv.highlightColor = Color.TRANSPARENT
    }

    private fun onWordTapped(word: String) {
        highlightedWord = word
        binding.etSelectedWord.setText(word)
        binding.etSelectedWord.setSelection(word.length)
        cardClickedWords.add(word)
        rebuildWordChips()

        // Refresh highlight on both question and answer
        currentCard()?.let { card ->
            setClickableChineseText(binding.tvQuestion, card.question)
            setClickableChineseText(binding.tvAnswer, card.answer)
        }
    }

    private fun rebuildWordChips() {
        val container = binding.wordChipContainer
        container.removeAllViews()
        if (cardClickedWords.isEmpty()) {
            val hint = TextView(this).apply {
                text = "터치한 단어가 여기에 버튼으로 모입니다 (예: 麻烦 → '麻烦 병음 뜻 예문')"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            }
            container.addView(hint)
            return
        }

        val density = resources.displayMetrics.density
        for (word in cardClickedWords) {
            val chip = TextView(this).apply {
                text = "✨ $word"
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
                setBackgroundResource(R.drawable.bg_word_chip)
                setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = (6 * density).toInt()
                layoutParams = lp
                setOnClickListener {
                    binding.etSelectedWord.setText(word)
                    launchGeminiSearch("$word 병음 뜻 예문")
                }
            }
            container.addView(chip)
        }
    }

    private fun launchGeminiSearch(query: String) {
        // 1. Copy exact query to clipboard so user can paste immediately if Gemini app ignores query param
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Gemini Query", query))
        Toast.makeText(this, "제미나이 검색어 복사됨: $query", Toast.LENGTH_SHORT).show()

        // 2. Open Gemini web/app with encoded query
        val url = "https://gemini.google.com/app?q=${Uri.encode(query)}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        try {
            startActivity(intent)
        } catch (_: Exception) {
            // Fallback to Google AI search if no browser/Gemini handler
            val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}"))
            startActivity(fallback)
        }
    }

    private fun speakChinese(text: String) {
        if (!ttsReady) {
            AlertDialog.Builder(this)
                .setTitle("중국어 TTS 음성 안내")
                .setMessage("기기에 중국어(간체) TTS 음성 데이터가 설치되어 있지 않습니다. TTS 설정 화면으로 이동할까요?")
                .setPositiveButton("설정 열기") { _, _ ->
                    try {
                        startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "설정 > 일반 > 글자 읽어주기에서 중국어 음성을 설치해 주세요.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("닫기", null)
                .show()
            return
        }
        tts?.setSpeechRate(ttsRate)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "tsc_tts_${System.currentTimeMillis()}")
    }

    // ==================== Filtering (Multi-Part & Multi-Level) ====================
    private fun applyFilters(resetIndex: Boolean) {
        filteredCards = allCards.filter { card ->
            val partOk = selectedParts.isEmpty() || selectedParts.contains(card.part)
            val levelOk = selectedLevels.isEmpty() || selectedLevels.contains(card.level)
            partOk && levelOk
        }.toMutableList()

        if (shuffleEnabled) {
            filteredCards.shuffle()
        } else {
            filteredCards.sortWith(compareBy<FlashCard> { it.part }.thenBy { it.no })
        }

        if (resetIndex || currentIndex >= filteredCards.size) {
            currentIndex = 0
        }

        val partLabel = if (selectedParts.isEmpty()) "전체 Part" else "Part " + selectedParts.sorted().joinToString(",")
        val levelLabel = if (selectedLevels.isEmpty()) "전체 Level" else selectedLevels.sorted().joinToString(",") { "L$it" }
        val orderLabel = if (shuffleEnabled) " · 랜덤" else ""
        binding.tvFilterSummary.text = "필터: $partLabel · $levelLabel$orderLabel"

        renderCurrentCard()
    }

    private fun showFilterDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_filter, null)
        val partContainer = view.findViewById<LinearLayout>(R.id.partCheckboxContainer)
        val levelContainer = view.findViewById<LinearLayout>(R.id.levelCheckboxContainer)
        val cbShuffle = view.findViewById<CheckBox>(R.id.cbShuffle)
        cbShuffle.isChecked = shuffleEnabled

        val availableParts = allCards.map { it.part }.distinct().sorted()
        val partCheckboxes = mutableMapOf<Int, CheckBox>()
        for (p in availableParts) {
            val count = allCards.count { it.part == p }
            val cb = CheckBox(this).apply {
                text = "Part $p (${count}문항)"
                isChecked = selectedParts.isEmpty() || selectedParts.contains(p)
            }
            partCheckboxes[p] = cb
            partContainer.addView(cb)
        }

        val levelCheckboxes = mutableMapOf<Int, CheckBox>()
        for (lv in 1..4) {
            val count = allCards.count { it.level == lv }
            val cb = CheckBox(this).apply {
                text = "L$lv (${count}문항)"
                isChecked = selectedLevels.isEmpty() || selectedLevels.contains(lv)
            }
            levelCheckboxes[lv] = cb
            levelContainer.addView(cb)
        }

        AlertDialog.Builder(this)
            .setTitle("Part / Level 학습 필터")
            .setView(view)
            .setPositiveButton("적용") { _, _ ->
                val chosenParts = partCheckboxes.filterValues { it.isChecked }.keys
                selectedParts.clear()
                if (chosenParts.size < availableParts.size) {
                    selectedParts.addAll(chosenParts)
                }

                val chosenLevels = levelCheckboxes.filterValues { it.isChecked }.keys
                selectedLevels.clear()
                if (chosenLevels.size < 4) {
                    selectedLevels.addAll(chosenLevels)
                }

                shuffleEnabled = cbShuffle.isChecked
                applyFilters(resetIndex = true)
            }
            .setNeutralButton("전체 초기화") { _, _ ->
                selectedParts.clear()
                selectedLevels.clear()
                shuffleEnabled = false
                applyFilters(resetIndex = true)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ==================== Font Customization Menu ====================
    private fun showFontDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_font, null)
        val tvLabel = view.findViewById<TextView>(R.id.tvFontSizeLabel)
        val seek = view.findViewById<SeekBar>(R.id.seekFontSize)
        val rgFamily = view.findViewById<RadioGroup>(R.id.rgFontFamily)
        val cbBold = view.findViewById<CheckBox>(R.id.cbBold)
        val tvPreview = view.findViewById<TextView>(R.id.tvFontPreview)

        var tempSize = fontSizeSp
        var tempFamily = fontFamilyIdx
        var tempBold = fontBold

        fun updatePreview() {
            tvLabel.text = "글자 크기: ${tempSize.toInt()}sp"
            tvPreview.textSize = tempSize
            val baseTf = when (tempFamily) {
                1 -> Typeface.SERIF
                2 -> Typeface.MONOSPACE
                else -> Typeface.SANS_SERIF
            }
            tvPreview.setTypeface(baseTf, if (tempBold) Typeface.BOLD else Typeface.NORMAL)
        }

        seek.progress = (tempSize - 14f).toInt().coerceIn(0, 18)
        when (tempFamily) {
            1 -> rgFamily.check(R.id.rbSerif)
            2 -> rgFamily.check(R.id.rbMono)
            else -> rgFamily.check(R.id.rbSans)
        }
        cbBold.isChecked = tempBold
        updatePreview()

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tempSize = 14f + progress
                updatePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        rgFamily.setOnCheckedChangeListener { _, checkedId ->
            tempFamily = when (checkedId) {
                R.id.rbSerif -> 1
                R.id.rbMono -> 2
                else -> 0
            }
            updatePreview()
        }
        cbBold.setOnCheckedChangeListener { _, isChecked ->
            tempBold = isChecked
            updatePreview()
        }

        AlertDialog.Builder(this)
            .setTitle("폰트 설정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                fontSizeSp = tempSize
                fontFamilyIdx = tempFamily
                fontBold = tempBold
                prefs.edit()
                    .putFloat("font_size", fontSizeSp)
                    .putInt("font_family", fontFamilyIdx)
                    .putBoolean("font_bold", fontBold)
                    .apply()
                applyFontSettings()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun applyFontSettings() {
        val baseTf = when (fontFamilyIdx) {
            1 -> Typeface.SERIF
            2 -> Typeface.MONOSPACE
            else -> Typeface.SANS_SERIF
        }
        val style = if (fontBold) Typeface.BOLD else Typeface.NORMAL
        binding.tvQuestion.textSize = fontSizeSp
        binding.tvQuestion.setTypeface(baseTf, style)
        binding.tvAnswer.textSize = (fontSizeSp - 1f).coerceAtLeast(13f)
        binding.tvAnswer.setTypeface(baseTf, style)
    }

    // ==================== Main Menu (Excel Import/Export, Add/Edit, TTS, Reset Panes) ====================
    private fun showMainMenuDialog() {
        val items = arrayOf(
            "📥 엑셀(.xlsx) 가져오기 (현재 목록 교체 · 모두 L1)",
            "➕ 엑셀(.xlsx) 추가 가져오기 (기존 목록에 추가 · L1)",
            "📤 엑셀(.xlsx) 파일로 내보내기 (레벨 포함)",
            "✏️ 새 문항 직접 추가하기",
            "📝 현재 문항 수정 / 삭제하기",
            "🔊 TTS 말하기 속도 조절 (현재: ${ttsRate}x)",
            "↕️ 4분할 창 크기 기본값으로 초기화"
        )
        AlertDialog.Builder(this)
            .setTitle("TSC 단어장 메뉴")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        pendingImportReplace = true
                        importXlsxLauncher.launch(arrayOf(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "*/*"
                        ))
                    }
                    1 -> {
                        pendingImportReplace = false
                        importXlsxLauncher.launch(arrayOf(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "*/*"
                        ))
                    }
                    2 -> exportXlsxLauncher.launch("TSC_단어장_내보내기.xlsx")
                    3 -> showAddOrEditCardDialog(null)
                    4 -> currentCard()?.let { showAddOrEditCardDialog(it) }
                        ?: Toast.makeText(this, "수정할 문항이 없습니다.", Toast.LENGTH_SHORT).show()
                    5 -> showTtsRateDialog()
                    6 -> resetPaneWeights()
                }
            }
            .show()
    }

    private fun showTtsRateDialog() {
        val labels = arrayOf("0.7x (느리게)", "0.85x (조금 느리게)", "0.9x (권장)", "1.0x (보통)", "1.2x (빠르게)")
        val rates = floatArrayOf(0.7f, 0.85f, 0.9f, 1.0f, 1.2f)
        val cur = rates.indexOfFirst { kotlin.math.abs(it - ttsRate) < 0.03f }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("중국어 TTS 속도 선택")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                ttsRate = rates[which]
                prefs.edit().putFloat("tts_rate", ttsRate).apply()
                tts?.setSpeechRate(ttsRate)
                Toast.makeText(this, "TTS 속도가 ${ttsRate}x로 설정되었습니다.", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showAddOrEditCardDialog(existing: FlashCard?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_card, null)
        val etPart = view.findViewById<EditText>(R.id.etPart)
        val etNo = view.findViewById<EditText>(R.id.etNo)
        val etQuestion = view.findViewById<EditText>(R.id.etQuestion)
        val etAnswer = view.findViewById<EditText>(R.id.etAnswer)

        if (existing != null) {
            etPart.setText(existing.part.toString())
            etNo.setText(existing.no.toString())
            etQuestion.setText(existing.question)
            etAnswer.setText(existing.answer)
        } else {
            val defaultPart = currentCard()?.part ?: 3
            val nextNo = (allCards.filter { it.part == defaultPart }.maxOfOrNull { it.no } ?: 0) + 1
            etPart.setText(defaultPart.toString())
            etNo.setText(nextNo.toString())
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "새 문항 추가 (최초 L1)" else "문항 수정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                val part = etPart.text.toString().toIntOrNull() ?: 3
                val no = etNo.text.toString().toIntOrNull() ?: 1
                val q = etQuestion.text.toString().trim()
                val a = etAnswer.text.toString().trim()
                if (q.isEmpty() || a.isEmpty()) {
                    Toast.makeText(this, "문제와 답안을 모두 입력해 주세요.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (existing == null) {
                    allCards.add(FlashCard(part = part, no = no, question = q, answer = a, level = 1))
                } else {
                    existing.part = part
                    existing.no = no
                    existing.question = q
                    existing.answer = a
                }
                repository.saveCards(allCards)
                applyFilters(resetIndex = existing == null)
                Toast.makeText(this, "저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)

        if (existing != null) {
            builder.setNeutralButton("삭제") { _, _ ->
                allCards.removeAll { it.id == existing.id }
                repository.saveCards(allCards)
                applyFilters(resetIndex = false)
                Toast.makeText(this, "문항이 삭제되었습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun importExcelFromUri(uri: Uri, replace: Boolean) {
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                val imported = XlsxHelper.readCards(input)
                if (imported.isEmpty()) {
                    Toast.makeText(this, "엑셀 파일에서 문항을 찾지 못했습니다. (Part, No., Question, Answer 열 확인)", Toast.LENGTH_LONG).show()
                    return
                }
                if (replace) {
                    // Fresh import: initialize all items without explicit Level to L1
                    allCards = imported.toMutableList()
                } else {
                    allCards.addAll(imported)
                }
                repository.saveCards(allCards)
                selectedParts.clear()
                selectedLevels.clear()
                applyFilters(resetIndex = true)
                Toast.makeText(this, "${imported.size}개 문항을 성공적으로 불러왔습니다!", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "엑셀 불러오기 오류: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun exportExcelToUri(uri: Uri) {
        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                XlsxHelper.writeCards(output, allCards)
                Toast.makeText(this, "총 ${allCards.size}개 문항을 엑셀(.xlsx)로 내보냈습니다!", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "엑셀 내보내기 오류: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ==================== Draggable 4-Pane Resizing ====================
    private fun applyPaneWeightsFromPrefs() {
        setPaneWeight(binding.pane1, prefs.getFloat("w_pane1", 1.35f))
        setPaneWeight(binding.pane2, prefs.getFloat("w_pane2", 2.35f))
        setPaneWeight(binding.pane3, prefs.getFloat("w_pane3", 3.60f))
        setPaneWeight(binding.pane4, prefs.getFloat("w_pane4", 2.70f))
    }

    private fun resetPaneWeights() {
        prefs.edit()
            .putFloat("w_pane1", 1.35f)
            .putFloat("w_pane2", 2.35f)
            .putFloat("w_pane3", 3.60f)
            .putFloat("w_pane4", 2.70f)
            .apply()
        applyPaneWeightsFromPrefs()
        Toast.makeText(this, "4개 창 크기가 기본값으로 초기화되었습니다.", Toast.LENGTH_SHORT).show()
    }

    private fun setPaneWeight(view: View, weight: Float) {
        val lp = view.layoutParams as LinearLayout.LayoutParams
        lp.weight = weight
        view.layoutParams = lp
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragDividers() {
        attachDivider(binding.divider12, binding.pane1, binding.pane2, "w_pane1", "w_pane2", minTop = 0.9f, minBottom = 1.2f)
        attachDivider(binding.divider23, binding.pane2, binding.pane3, "w_pane2", "w_pane3", minTop = 1.2f, minBottom = 1.5f)
        attachDivider(binding.divider34, binding.pane3, binding.pane4, "w_pane3", "w_pane4", minTop = 1.5f, minBottom = 1.6f)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDivider(
        handle: View,
        topPane: View,
        bottomPane: View,
        topKey: String,
        bottomKey: String,
        minTop: Float,
        minBottom: Float
    ) {
        var lastY = 0f
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - lastY
                    lastY = event.rawY
                    val totalHeight = (binding.rootContainer.height.toFloat()).coerceAtLeast(1f)
                    val totalWeight = getPaneWeight(binding.pane1) +
                        getPaneWeight(binding.pane2) +
                        getPaneWeight(binding.pane3) +
                        getPaneWeight(binding.pane4)
                    val deltaWeight = (dy / totalHeight) * totalWeight

                    val curTop = getPaneWeight(topPane)
                    val curBottom = getPaneWeight(bottomPane)
                    val sum = curTop + curBottom
                    val newTop = (curTop + deltaWeight).coerceIn(minTop, sum - minBottom)
                    val newBottom = sum - newTop

                    setPaneWeight(topPane, newTop)
                    setPaneWeight(bottomPane, newBottom)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.edit()
                        .putFloat(topKey, getPaneWeight(topPane))
                        .putFloat(bottomKey, getPaneWeight(bottomPane))
                        .apply()
                    true
                }
                else -> false
            }
        }
    }

    private fun getPaneWeight(view: View): Float {
        return (view.layoutParams as LinearLayout.LayoutParams).weight
    }
}
