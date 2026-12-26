package com.hoverpdf.reader

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.AssetManager
import android.content.res.Configuration
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.legere.pdfiumandroid.PdfPasswordException
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity(), PdfView.Listener {
    private val d by lazy { resources.displayMetrics.density }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var store: Store
    private lateinit var engine: PdfEngine
    private lateinit var meanings: Meanings
    private lateinit var translator: SentenceTranslator

    private lateinit var root: LinearLayout
    private lateinit var bar: LinearLayout
    private lateinit var openButton: ImageButton
    private lateinit var themeButton: ImageButton
    private lateinit var name: TextView
    private lateinit var pageInfo: TextView
    private lateinit var switch: LinearLayout
    private lateinit var hindi: TextView
    private lateinit var english: TextView
    private lateinit var stage: FrameLayout
    private lateinit var pdf: PdfView
    private lateinit var card: HoverCard
    private lateinit var home: ScrollView
    private lateinit var homeList: LinearLayout
    private lateinit var progress: ProgressBar

    private var dark = false
    private var mode = Mode.HINDI
    private var palette = Palette.LIGHT

    private var current: Recent? = null            // open document
    private var openCount = 0                      // invalidates loads that were overtaken by another one
    private var selection: Pair<String, RectF>? = null
    private var request = 0

    private val picker = registerForActivityResult(object : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: android.content.Context, input: Array<String>) =
            super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }) { uri -> if (uri != null) open(uri) }

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { if (pdf.hasSelection()) pdf.clearSelection() else closeDocument() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        mode = store.mode
        dark = store.dark(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        engine = PdfEngine(this)
        val maps = listOf("hi.bin", "en.bin", "lemma.bin").map { map(it) }
        val easy = assets.open("easy.txt").use { it.reader().readLines().toHashSet() }
        meanings = Meanings(Dictionary(maps[0]), Dictionary(maps[1]), Dictionary(maps[2]), easy)
        io.execute { maps.forEach { it.load() } }      // page the dictionaries in before the first tap
        translator = SentenceTranslator { onTranslatorState() }

        buildViews()
        applyMode()
        applyTheme()
        showHome()
        onBackPressedDispatcher.addCallback(this, back)
        translator.prepare()

        val restored = savedInstanceState?.getString("uri")
        if (restored != null) open(Uri.parse(restored)) else if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.let { open(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        current?.let { outState.putString("uri", it.uri) }
    }

    override fun onStart() { super.onStart(); translator.prepare() }
    override fun onStop() { super.onStop(); savePosition() }

    override fun onDestroy() {
        super.onDestroy()
        openCount++
        engine.close()
        translator.close()
        io.shutdown()
    }

    private fun map(asset: String): MappedByteBuffer = assets.openFd(asset).use { f ->
        FileInputStream(f.fileDescriptor).use { it.channel.map(FileChannel.MapMode.READ_ONLY, f.startOffset, f.length) }
    }

    // ================= selection -> meaning =================

    override fun onSelected(text: String, bounds: RectF) {
        selection = text to bounds
        answer(text, bounds)
    }

    override fun onCardObsolete() {
        if (selection == null) return
        request++
        selection = null
        main.removeCallbacks(prefetch)
        card.hide()
    }

    private fun answer(text: String, bounds: RectF) {
        val t0 = System.nanoTime()
        val id = ++request
        val asked = mode
        val m = meanings.lookup(text, asked)
        val took = { "%.1f ms".format(Locale.ENGLISH, (System.nanoTime() - t0) / 1e6) }
        val sentence = m.translate
        main.removeCallbacks(prefetch)

        if (sentence == null) {
            if (m.senses.isEmpty()) card.showText(bounds, m.title, getString(R.string.no_meaning), "")
            else card.showSenses(bounds, m.title, m.senses, asked, m.listing, took())
            if (asked == Mode.HINDI) main.postDelayed(prefetch, 250)
            return
        }

        translator.cached(sentence)?.let { card.showText(bounds, m.title, it, took()); return }
        val ready = translator.state == SentenceTranslator.State.READY
        val note = getString(if (translator.state == SentenceTranslator.State.FAILED) R.string.pack_offline else R.string.pack_loading)
        if (!ready) {
            // Word by word until the language pack has arrived.
            if (m.senses.isEmpty()) card.showText(bounds, m.title, getString(R.string.no_pack_yet), note)
            else card.showSenses(bounds, m.title, m.senses, asked, true, note)
            translator.prepare()
            return
        }
        card.showText(bounds, m.title, "\u2026", "")
        translator.translate(sentence) { result ->
            if (id != request) return@translate
            when {
                result != null -> card.showText(bounds, m.title, result, took())
                m.senses.isNotEmpty() -> card.showSenses(bounds, m.title, m.senses, asked, true, "")
                else -> card.showText(bounds, m.title, getString(R.string.no_meaning), "")
            }
        }
    }

    /** After a word was tapped, its line and sentence are likely next: translate them while the user reads. */
    private val prefetch = Runnable {
        if (translator.state != SentenceTranslator.State.READY || mode != Mode.HINDI) return@Runnable
        for (t in pdf.neighbours()) if (t.length < 600 && translator.cached(t) == null) translator.translate(t) { }
    }

    private fun onTranslatorState() {
        if (translator.state == SentenceTranslator.State.DOWNLOADING) return
        // The pack arrived while a word-by-word card is open: replace it by the real translation.
        selection?.let { (t, b) -> answer(t, b) }
    }

    override fun onPageChanged(page: Int, count: Int) { pageInfo.text = getString(R.string.page_of, page + 1, count) }

    // ================= documents =================

    private fun pick() {
        val types = arrayOf("application/pdf", "application/x-pdf")
        try { picker.launch(types) } catch (e: ActivityNotFoundException) { toast(R.string.no_picker) }
    }

    private fun open(uri: Uri, password: String? = null) {
        savePosition()
        val id = ++openCount
        // Lets the file be reopened from the recent list; files handed over by other apps may not allow it.
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val known = store.recents().firstOrNull { it.uri == uri.toString() }
        progress.visibility = View.VISIBLE
        io.execute {
            val result = runCatching { fileName(uri) to descriptor(uri) }
            main.post {
                val (title, fd) = result.getOrElse {
                    if (id == openCount) failed(uri, it)
                    return@post
                }
                if (id != openCount) { fd.close(); return@post }
                current = null
                pdf.clearDocument()
                engine.open(fd, password, known?.page ?: 0, onOpen = { n, page, aspect ->
                    progress.visibility = View.GONE
                    val r = Recent(uri.toString(), title, page, known?.fraction ?: 0f, known?.zoom ?: 1f, n)
                    current = r
                    if (reopenable(uri)) store.put(r)
                    showReader(title)
                    pdf.setDocument(n, page, r.fraction, r.zoom, aspect)
                }, onError = {
                    if (it is PdfPasswordException) askPassword(uri, password != null) else failed(uri, it)
                })
            }
        }
    }

    private fun reopenable(uri: Uri) = uri.scheme == "file" || contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

    private fun failed(uri: Uri, e: Throwable) {
        progress.visibility = View.GONE
        android.util.Log.w("HoverPdf", "Cannot open $uri", e)
        val gone = e is FileNotFoundException || e is SecurityException
        if (gone) store.remove(uri.toString())
        toast(if (gone) R.string.cannot_find else R.string.cannot_open)
        closeDocument()
    }

    private fun fileName(uri: Uri): String {
        val n = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return n ?: uri.lastPathSegment?.substringAfterLast('/') ?: "PDF"
    }

    /** Files on the phone are read in place; Drive and other online files are copied first, as Pdfium needs random access. */
    private fun descriptor(uri: Uri): ParcelFileDescriptor {
        val local = uri.scheme == "file" || uri.authority in LOCAL
        val fd = contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException(uri.toString())
        if (local && runCatching { Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_CUR) }.isSuccess && fd.statSize > 0) return fd
        val copy = File(cacheDir, "open-${System.nanoTime()}.pdf")
        cacheDir.listFiles { f -> f.name.startsWith("open-") }?.forEach { it.delete() }   // open descriptors stay valid
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { i -> copy.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        return ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun savePosition() {
        val c = current ?: return
        val (p, f, z) = pdf.position()
        val r = Recent(c.uri, c.name, p, f, z, c.pages)
        current = r
        if (reopenable(Uri.parse(c.uri))) store.put(r)
    }

    private fun closeDocument() {
        savePosition()
        openCount++
        current = null
        pdf.clearDocument()
        engine.close()
        showHome()
    }

    private fun askPassword(uri: Uri, wrong: Boolean) {
        progress.visibility = View.GONE
        showHome()
        val input = EditText(dialogContext()).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        dialog(if (wrong) R.string.password_wrong else R.string.password_needed, input) { open(uri, input.text.toString()) }
    }

    private fun askPage() {
        val n = current?.pages ?: return
        val input = EditText(dialogContext()).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "1 \u2013 $n" }
        dialog(R.string.go_to_page, input) { input.text.toString().toIntOrNull()?.let { pdf.goToPage(it - 1) } }
    }

    private fun dialogContext() = android.view.ContextThemeWrapper(this,
        if (dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert)

    private fun dialog(title: Int, input: EditText, ok: () -> Unit) {
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        val dlg = AlertDialog.Builder(dialogContext()).setTitle(title).setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ -> ok() }.setNegativeButton(android.R.string.cancel, null).create()
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    // ================= views =================

    private fun dp(v: Int) = (v * d).toInt()
    private fun toast(t: Int) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun buildViews() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, dp(4), 0) }
        openButton = icon(R.drawable.ic_folder, R.string.open_pdf) { pick() }
        openButton.id = R.id.open_button
        themeButton = icon(R.drawable.ic_moon, R.string.dark_mode) {
            dark = !dark
            store.setDark(dark)
            applyTheme()
        }
        themeButton.id = R.id.theme_button
        name = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        pageInfo = TextView(this).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); isSingleLine = true; id = R.id.page_info }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(8), 0)
            addView(name); addView(pageInfo)
            setOnClickListener { askPage() }
        }
        hindi = segment(R.string.hindi, Mode.HINDI, R.id.mode_hindi)
        english = segment(R.string.english, Mode.ENGLISH, R.id.mode_english)
        switch = LinearLayout(this).apply { setPadding(dp(3), dp(3), dp(3), dp(3)); addView(hindi); addView(english) }
        bar.addView(openButton, LinearLayout.LayoutParams(dp(44), dp(48)))
        bar.addView(titles, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        bar.addView(switch, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        bar.addView(themeButton, LinearLayout.LayoutParams(dp(44), dp(48)))
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)))

        pdf = PdfView(this, engine).apply { listener = this@MainActivity; id = R.id.pdf_view; contentDescription = getString(R.string.pdf_page) }
        card = HoverCard(this).apply {
            onLine = { pdf.expand(PdfView.Span.LINE) }
            onSentence = { pdf.expand(PdfView.Span.SENTENCE) }
            onCopy = {
                selection?.let { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("text", it.first)) }
                toast(R.string.copied)
            }
        }
        homeList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(24)) }
        home = ScrollView(this).apply { addView(homeList) }
        progress = ProgressBar(this).apply { visibility = View.GONE }
        stage = FrameLayout(this).apply {
            clipChildren = false
            addView(pdf, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(card, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(home, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(progress, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        }
        root.addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun icon(res: Int, label: Int, run: () -> Unit) = ImageButton(this).apply {
        setImageResource(res)
        contentDescription = getString(label)
        val v = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, v, true)
        setBackgroundResource(v.resourceId)
        setOnClickListener { run() }
    }

    private fun segment(label: Int, m: Mode, viewId: Int) = TextView(this).apply {
        id = viewId
        setText(label)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        minHeight = dp(34)
        minWidth = dp(54)
        setPadding(dp(9), 0, dp(9), 0)
        setOnClickListener {
            if (mode == m) return@setOnClickListener
            mode = m
            store.mode = m
            applyMode()
            selection?.let { (t, b) -> answer(t, b) }      // an open card switches language in place
        }
    }

    private fun applyMode() {
        for ((v, m) in listOf(hindi to Mode.HINDI, english to Mode.ENGLISH)) {
            val on = mode == m
            v.isSelected = on
            v.background = if (on) GradientDrawable().apply { cornerRadius = 17 * d; setColor(palette.accent) } else null
            v.setTextColor(if (on) palette.onAccent else palette.dim)
        }
    }

    private fun applyTheme() {
        palette = if (dark) Palette.DARK else Palette.LIGHT
        val clear = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, 0x66000000)
        enableEdgeToEdge(style, style)
        root.setBackgroundColor(palette.surface)
        bar.setBackgroundColor(palette.surface)
        home.setBackgroundColor(palette.bg)
        name.setTextColor(palette.text)
        pageInfo.setTextColor(palette.dim)
        switch.background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(palette.bg); setStroke(maxOf(1, d.toInt()), palette.line) }
        openButton.imageTintList = ColorStateList.valueOf(palette.text)
        themeButton.imageTintList = ColorStateList.valueOf(palette.text)
        themeButton.setImageResource(if (dark) R.drawable.ic_sun else R.drawable.ic_moon)
        themeButton.contentDescription = getString(if (dark) R.string.light_mode else R.string.dark_mode)
        pdf.dark = dark
        card.setPalette(palette)
        applyMode()
        if (home.visibility == View.VISIBLE) fillHome()
        selection?.let { (t, b) -> answer(t, b) }
    }

    private fun showReader(title: String) {
        name.text = title
        pageInfo.visibility = View.VISIBLE
        home.visibility = View.GONE
        pdf.visibility = View.VISIBLE
        back.isEnabled = true
    }

    private fun showHome() {
        name.setText(R.string.app_name)
        pageInfo.visibility = View.GONE
        pdf.visibility = View.INVISIBLE
        home.visibility = View.VISIBLE
        back.isEnabled = false
        fillHome()
    }

    private fun fillHome() {
        homeList.removeAllViews()
        fun text(t: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            text = t
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        fun shape(color: Int) = RippleDrawable(ColorStateList.valueOf(0x33888888), GradientDrawable().apply { cornerRadius = 12 * d; setColor(color) }, null)
        val open = text(getString(R.string.open_pdf), 16f, palette.onAccent, true).apply {
            gravity = Gravity.CENTER
            background = shape(palette.accent)
            setOnClickListener { pick() }
        }
        homeList.addView(open, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
        homeList.addView(text(getString(R.string.how_to), 14f, palette.dim).apply { setLineSpacing(3 * d, 1f); setPadding(dp(2), dp(16), 0, 0) })
        val recents = store.recents()
        if (recents.isEmpty()) return
        homeList.addView(text(getString(R.string.recent), 15f, palette.text, true).apply { setPadding(dp(2), dp(26), 0, dp(8)) })
        for (r in recents) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = shape(palette.surface)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                addView(text(r.name, 15f, palette.text).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                addView(text(getString(R.string.page_of, r.page + 1, r.pages), 12f, palette.dim))
                setOnClickListener { open(Uri.parse(r.uri)) }
                setOnLongClickListener { store.remove(r.uri); fillHome(); true }
            }
            homeList.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }

    private companion object {
        val LOCAL = setOf("com.android.externalstorage.documents", "com.android.providers.downloads.documents", "com.android.providers.media.documents", "media")
    }
}
