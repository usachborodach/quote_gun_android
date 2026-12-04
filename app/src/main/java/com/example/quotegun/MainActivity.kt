package com.example.quotegun

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.ActionBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class CategoryInfo(
    val name: String,
    val total: Int,
    val hash: String
)

class MainActivity : AppCompatActivity() {

    private companion object {
        const val KEY_QUOTES = "currentBatchQuotes"

        // Сколько цитат показывать одним «экраном»
        const val BATCH_SIZE = 10

        const val DECK_PREFS = "deck"
        const val KEY_DECK_ORDER = "deckOrder"
        const val KEY_DECK_INDEX = "deckIndex"
        const val KEY_LAST_UPDATED = "lastUpdatedMillis"
        const val KEY_CURRENT_CATEGORY = "currentCategory"
        const val KEY_CATEGORIES = "knownCategories"
        const val KEY_CATEGORY_HASH = "categoryHash"

        const val BASE_URL = "https://quotegun.usachborodach.ru"
        const val API_CATEGORIES = "$BASE_URL/api/categories"
        const val DEFAULT_CATEGORY = "jokes"

        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 15_000
    }

    private lateinit var quotes: List<String>

    // «Колода»: перемешанный список цитат текущей категории. Показываем
    // окнами по BATCH_SIZE; за один проход окно ни разу не повторяется.
    private var deck: List<String> = emptyList()
    private var deckIndex = 0

    // Список категорий с сервера (последний успешный /api/categories)
    private var categories: List<CategoryInfo> = emptyList()
    private var currentCategory: String = DEFAULT_CATEGORY

    private lateinit var quotesContainer: LinearLayout
    private lateinit var button: Button
    private lateinit var buttonBack: Button
    private lateinit var updatedLabel: TextView
    private lateinit var categoryChip: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        quotesContainer = findViewById(R.id.quotesContainer)
        button = findViewById(R.id.button)
        buttonBack = findViewById(R.id.buttonBack)

        setupActionBar()
        currentCategory = deckPrefs().getString(KEY_CURRENT_CATEGORY, DEFAULT_CATEGORY)
            ?: DEFAULT_CATEGORY
        updateCategoryChip()
        categoryChip.setOnClickListener { showCategoryChooser() }

        updateUpdatedLabel()

        // 1. Мгновенно: кеш → пусто
        quotes = loadFromCache(currentCategory) ?: emptyList()
        initDeck(quotes)

        button.setOnClickListener { showNextBatch() }
        buttonBack.setOnClickListener { showPreviousBatch() }

        if (savedInstanceState != null) {
            val saved = savedInstanceState.getStringArrayList(KEY_QUOTES)
            if (saved != null && saved.isNotEmpty()) {
                renderBatch(saved)
                updateBackButton()
            } else {
                showCurrentBatch()
            }
        } else {
            showCurrentBatch()
        }

        // 2. В фоне: сверить хеши категорий и докачать недостающие (только на Wi-Fi)
        refreshFromNetwork()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(KEY_QUOTES, ArrayList(currentBatch()))
    }

    private fun setupActionBar() {
        val themedContext = supportActionBar?.themedContext ?: this
        val custom = LayoutInflater.from(themedContext)
            .inflate(R.layout.actionbar_title, null)
        updatedLabel = custom.findViewById(R.id.actionbarUpdated)
        categoryChip = custom.findViewById(R.id.actionbarCategory)
        supportActionBar?.apply {
            setDisplayShowTitleEnabled(false)
            setDisplayShowCustomEnabled(true)
            setCustomView(
                custom,
                ActionBar.LayoutParams(
                    ActionBar.LayoutParams.MATCH_PARENT,
                    ActionBar.LayoutParams.MATCH_PARENT
                )
            )
        }
    }

    // ─── Категории ──────────────────────────────────────────────────────────

    private fun updateCategoryChip() {
        categoryChip.text = currentCategory
    }

    private fun updateUpdatedLabel() {
        val updated = deckPrefs().getLong(categoryKey(KEY_LAST_UPDATED), 0L)
        val text = if (updated > 0L) {
            val formatted = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
                .format(Date(updated))
            getString(R.string.updated_at, formatted)
        } else {
            getString(R.string.updated_at, "—")
        }
        updatedLabel.text = text
    }

    private fun showCategoryChooser() {
        val names = (categories.map { it.name } + knownCategories() +
            listOf(currentCategory, DEFAULT_CATEGORY))
            .distinct()
            .sortedBy { it.lowercase(Locale.ROOT) }
        if (names.isEmpty()) return

        val labels = names.map { name ->
            val total = categories.firstOrNull { it.name == name }?.total
            if (total != null) "$name ($total)" else name
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.select_category)
            .setSingleChoiceItems(labels, names.indexOf(currentCategory)) { dialog, which ->
                dialog.dismiss()
                selectCategory(names[which])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun selectCategory(name: String) {
        if (name == currentCategory) return
        currentCategory = name
        deckPrefs().edit().putString(KEY_CURRENT_CATEGORY, name).apply()
        addKnownCategory(name)
        updateCategoryChip()
        updateUpdatedLabel()

        val cached = loadFromCache(name)
        if (cached != null && cached.isNotEmpty()) {
            quotes = cached
            initDeck(cached)
            showCurrentBatch()
            // сверить хеш категории и докачать остальные, если есть Wi-Fi
            refreshFromNetwork()
        } else {
            // нет кеша — покажем заглушку и скачаем категорию сразу
            // (явное переключение не ждёт Wi-Fi)
            quotes = emptyList()
            deck = emptyList()
            deckIndex = 0
            button.isEnabled = false
            buttonBack.isEnabled = false
            renderPlaceholder(getString(R.string.loading))
            downloadCategoryNow(name)
        }
    }

    private fun knownCategories(): Set<String> =
        deckPrefs().getStringSet(KEY_CATEGORIES, emptySet()) ?: emptySet()

    private fun addKnownCategory(name: String) {
        deckPrefs().edit()
            .putStringSet(KEY_CATEGORIES, knownCategories() + name)
            .apply()
    }

    private fun storeCategories(list: List<CategoryInfo>) {
        deckPrefs().edit()
            .putStringSet(KEY_CATEGORIES, list.map { it.name }.toSet())
            .apply()
    }

    // ─── Колода и показы по 10 цитат ───────────────────────────────────────

    // Восстанавливаем колоду прошлого запуска (пройденные цитаты остаются
    // пройденными), если она совместима с текущим списком. Иначе перемешиваем.
    // Состояние колоды хранится отдельно для каждой категории.
    private fun initDeck(items: List<String>) {
        val prefs = deckPrefs()
        val savedOrder = prefs.getString(categoryKey(KEY_DECK_ORDER), null)

        if (savedOrder != null) {
            val restored = try {
                val arr = JSONArray(savedOrder)
                (0 until arr.length()).map { arr.getString(it) }.filter { it in items }
            } catch (e: Exception) {
                emptyList()
            }
            if (restored.isNotEmpty()) {
                deck = restored
                deckIndex = prefs.getInt(categoryKey(KEY_DECK_INDEX), 0)
                    .coerceIn(0, (restored.size - 1).coerceAtLeast(0))
                // выровнять окно по началу десятки, если цитаты изменились
                deckIndex -= deckIndex % BATCH_SIZE
                return
            }
        }

        deck = items.shuffled()
        deckIndex = 0
        saveDeck()
    }

    private fun saveDeck() {
        val order = JSONArray()
        deck.forEach { order.put(it) }
        deckPrefs().edit()
            .putString(categoryKey(KEY_DECK_ORDER), order.toString())
            .putInt(categoryKey(KEY_DECK_INDEX), deckIndex)
            .apply()
    }

    private fun currentBatch(): List<String> =
        deck.drop(deckIndex).take(BATCH_SIZE)

    private fun showCurrentBatch() {
        if (deck.isEmpty()) {
            renderPlaceholder(getString(R.string.no_quotes))
            button.isEnabled = false
            buttonBack.isEnabled = false
            return
        }
        deckIndex = deckIndex.coerceIn(0, ((deck.size - 1) / BATCH_SIZE) * BATCH_SIZE)
        renderBatch(currentBatch())
        button.isEnabled = true
        updateBackButton()
    }

    private fun showNextBatch() {
        if (deck.isEmpty()) return
        if (deckIndex + BATCH_SIZE >= deck.size) {
            // круг пройден — раздаём новую колоду
            deck = quotes.shuffled()
            deckIndex = 0
        } else {
            deckIndex += BATCH_SIZE
        }
        saveDeck()
        showCurrentBatch()
    }

    private fun showPreviousBatch() {
        if (deckIndex == 0) return
        deckIndex = (deckIndex - BATCH_SIZE).coerceAtLeast(0)
        saveDeck()
        showCurrentBatch()
    }

    private fun updateBackButton() {
        buttonBack.isEnabled = deck.isNotEmpty() && deckIndex > 0
    }

    // Обновление списком с сервером применяется сразу: пройденная часть
    // колоды сохраняется, непройденные и новые цитаты перемешиваются
    // и ставятся после текущего окна.
    private fun rebuildDeck(newItems: List<String>) {
        if (newItems.isEmpty()) return
        val current = currentBatch().toSet()
        val old = deck.toSet()

        val seen = deck.take(deckIndex + BATCH_SIZE).filter { it in newItems }
        val unseen = deck.drop(deckIndex + BATCH_SIZE).filter { it in newItems }
        val added = newItems.filter { it !in old }

        deck = seen + (unseen + added).shuffled()
        // Текущее окно — последнее в пройденной части
        deckIndex = ((seen.size - 1).coerceAtLeast(0) / BATCH_SIZE) * BATCH_SIZE
        saveDeck()
    }

    // ─── Отрисовка ──────────────────────────────────────────────────────────

    private fun renderPlaceholder(text: String) {
        quotesContainer.removeAllViews()
        quotesContainer.addView(
            makeQuoteView(text).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, 0, 0, 0)
                isClickable = false
            }
        )
    }

    private fun renderBatch(batch: List<String>) {
        quotesContainer.removeAllViews()
        for (quote in batch) {
            quotesContainer.addView(makeQuoteView(quote))
        }
    }

    // Одна цитата — кликабельный TextView: клик копирует текст,
    // как на веб-странице quote_gun
    private fun makeQuoteView(text: String): TextView =
        TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (20f * resources.displayMetrics.density).toInt() }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            val extra = (6f * resources.displayMetrics.density).toInt()
            setLineSpacing(extra.toFloat(), 1f)
            this.text = text
            val outValue = TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                setBackgroundResource(outValue.resourceId)
            }
            setPadding(8, 4, 8, 4)
            setOnClickListener { copyToClipboard(text) }
        }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText("quote", text))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    // ─── Загрузка ───────────────────────────────────────────────────────────

    private fun cacheFileFor(category: String): File =
        File(filesDir, "cache_${safeFileName(category)}.json")

    private fun safeFileName(name: String): String =
        name.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("") +
            '-' + name.hashCode()

    private fun loadFromCache(category: String): List<String>? = try {
        val f = cacheFileFor(category)
        if (!f.exists()) null else parseQuotesJson(f.readText(Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    private fun parseQuotesJson(json: String): List<String> {
        val array = JSONArray(json)
        return (0 until array.length()).map { i -> array.getString(i) }
    }

    // ─── Сеть ───────────────────────────────────────────────────────────────

    // Автоматическое обновление: сначала сверяем хеши категорий из
    // /api/categories и качаем /api/quotes/<category> только если хеш
    // текущей категории изменился (или кеша нет). Плюс тихо докачиваем
    // категории без кеша, чтобы переключение было мгновенным.
    private fun refreshFromNetwork() {
        if (!isOnWifi()) return

        Thread {
            val requestedCategory = currentCategory
            val fresh = try {
                fetchCategories()
            } catch (e: Exception) {
                return@Thread
            }

            val info = fresh.firstOrNull { it.name == requestedCategory }
            val updatedQuotes =
                if (info != null && categoryNeedsUpdate(requestedCategory, info.hash)) {
                    downloadCategory(requestedCategory, info.hash)
                } else {
                    null
                }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                categories = fresh
                storeCategories(fresh)
                updateCategoryChip()
                if (updatedQuotes != null && requestedCategory == currentCategory) {
                    val wasEmpty = deck.isEmpty()
                    quotes = updatedQuotes
                    rebuildDeck(updatedQuotes)
                    // Текущее окно на экране не трогаем, кроме случая,
                    // когда до обновления показывали пустоту
                    if (wasEmpty && deck.isNotEmpty()) {
                        showCurrentBatch()
                    } else {
                        updateBackButton()
                    }
                    updateUpdatedLabel()
                }
            }

            for (c in fresh) {
                if (c.name != requestedCategory && categoryNeedsUpdate(c.name, c.hash)) {
                    downloadCategory(c.name, c.hash)
                }
            }
        }.start()
    }

    // Явное скачивание категории по выбору пользователя — без ограничения Wi-Fi.
    private fun downloadCategoryNow(category: String) {
        Thread {
            val hash = try {
                fetchCategories().firstOrNull { it.name == category }?.hash
            } catch (e: Exception) {
                null
            }
            val downloaded = downloadCategory(category, hash)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (category != currentCategory) return@runOnUiThread
                if (downloaded != null && downloaded.isNotEmpty()) {
                    quotes = downloaded
                    initDeck(downloaded)
                    showCurrentBatch()
                    updateUpdatedLabel()
                } else {
                    renderPlaceholder(getString(R.string.no_quotes))
                }
            }
        }.start()
    }

    private fun fetchCategories(): List<CategoryInfo> {
        val json = JSONObject(httpGet(API_CATEGORIES))
        if (!json.optBoolean("success", true)) error("categories: success=false")
        val arr = json.getJSONArray("categories")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            CategoryInfo(
                name = o.getString("name"),
                total = o.optInt("total"),
                hash = o.getString("hash"),
            )
        }.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    // Скачивает полную выгрузку категории; кеш и хеш обновляет только при
    // непустом ответе. Возвращает список цитат или null при ошибке.
    private fun downloadCategory(category: String, hash: String?): List<String>? {
        val json = try {
            httpGet("$BASE_URL/api/quotes/${Uri.encode(category)}")
        } catch (e: Exception) {
            return null
        }
        val items = try {
            parseQuotesJson(json)
        } catch (e: Exception) {
            null
        }
        if (items.isNullOrEmpty()) return null
        writeCache(cacheFileFor(category), json)
        if (hash != null) {
            deckPrefs().edit().putString(categoryKeyOf(category, KEY_CATEGORY_HASH), hash).apply()
            markUpdated(category)
        }
        return items
    }

    private fun categoryNeedsUpdate(category: String, hash: String): Boolean =
        !cacheFileFor(category).exists() ||
            deckPrefs().getString(categoryKeyOf(category, KEY_CATEGORY_HASH), null) != hash

    private fun deckPrefs(): SharedPreferences =
        getSharedPreferences(DECK_PREFS, Context.MODE_PRIVATE)

    // Ключи prefs (и кеш-файлов) — отдельные для каждой категории
    private fun categoryKey(base: String): String = categoryKeyOf(currentCategory, base)

    private fun categoryKeyOf(category: String, base: String): String = "$base:$category"

    private fun markUpdated(category: String) {
        deckPrefs().edit()
            .putLong(categoryKeyOf(category, KEY_LAST_UPDATED), System.currentTimeMillis())
            .apply()
    }

    private fun writeCache(dst: File, json: String) {
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        if (!tmp.renameTo(dst)) {
            dst.writeText(json, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    // Accept-Encoding не ставим вручную: HttpURLConnection сам запрашивает
    // gzip и прозрачно распаковывает ответ (сжатие включено на nginx).
    private fun httpGet(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
