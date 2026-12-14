package straps.message.android

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.TextView
import straps.message.ChatEntry

internal class MessagesView(
    private val activity: Activity, dark: Boolean, private val refresh: () -> Unit, private val retry: () -> Unit,
    private val submit: (ChatEntry, String) -> Unit, private val read: (String, Set<String>) -> Unit
) {
    private data class Key(val pair: String, val id: String)
    private data class Draft(var text: String = "", var mid: String? = null, var explicit: Boolean = false, var scroll: Int? = null)
    private val drafts = mutableMapOf<Key, Draft>()
    private var threads = emptyMap<Key, List<ChatEntry>>()
    private var selected: Key? = null
    private var managing = false
    private var paired = false
    private var sheet: Dialog? = null
    private val paper = Color.parseColor(if (dark) "#101B20" else "#F7F7F2")
    private val surface = Color.parseColor(if (dark) "#203238" else "#FFFFFF")
    private val ink = Color.parseColor(if (dark) "#F6FAFA" else "#152B33")
    private val muted = Color.parseColor(if (dark) "#B5C8CD" else "#51656B")
    private val accent = Color.parseColor(if (dark) "#74E1D0" else "#00665F")
    private val teal = Color.rgb(0, 101, 95)
    private val colors = listOf("#7254AC", "#156A84", "#AA503A", "#386948", "#924975").map { Color.parseColor(it) }
    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun shape(color: Int, radius: Int = 18) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun View.pad(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))
    private fun weight() = LayoutParams(0, -2, 1f)
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun label(value: String, size: Int = 15, color: Int = ink, bold: Boolean = false) = TextView(activity).apply {
        text = value; textSize = size.toFloat(); setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    }
    private fun TextView.clip() = apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    fun machine(value: String) = label(value).apply { pad(12, 16); setTextIsSelectable(true) }
    fun style(button: Button, value: String) = with(button) {
        text = value; isAllCaps = false; minWidth = 0; minimumWidth = dp(48); minimumHeight = dp(48); pad(10, 4)
        setTextColor(if (value == "Remove") Color.rgb(213, 77, 73) else accent)
        background = activity.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let {
            try { it.getDrawable(0) } finally { it.recycle() }
        }
    }
    private fun action(value: String, id: String, description: String = value, click: () -> Unit) = Button(activity).apply {
        style(this, value); tag = id; contentDescription = description
        if (value.length == 1) textSize = 24f
        setOnClickListener { if (!locked) click() }
    }
    private fun field(prompt: String) = EditText(activity).apply {
        hint = prompt; isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        setTextColor(ink); setHintTextColor(muted); textSize = 16f; background = shape(surface, 22); pad(16, 11)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }
    val root = column().apply { setBackgroundColor(paper); isFocusableInTouchMode = true }
    val settings = column()
    val pairs = column()
    val status = label("", 13, muted).apply { tag = "status"; pad(4, 2); maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    private val header = row()
    private val body = column()
    private val scroll = ScrollView(activity).apply { addView(body); isSaveEnabled = false }
    private var restoreScroll = false
    private val unreadBubbles = mutableMapOf<String, View>()
    private val search = field("Search conversations")
    private val quote = label("", 13, accent).clip().apply { tag = "quote"; pad(8, 6) }
    private val composer = field("Message…").apply {
        tag = "composer"; inputType = inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE; maxLines = 4
    }
    private val send = action("↑", "send", "Send reply") {
        target()?.let { submit(it, composer.text.toString()) }
    }.apply { background = shape(teal, 24); setTextColor(Color.WHITE) }
    private val dock = column()
    var locked = true
        set(value) { field = value; composer.isEnabled = !value; send.isEnabled = !value }

    init {
        if (Build.VERSION.SDK_INT >= 35) root.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(dp(14) + safe.left, safe.top, dp(14) + safe.right, safe.bottom + dp(8)); insets
        } else root.pad(14, 8)
        if (!dark && Build.VERSION.SDK_INT >= 35) {
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            root.post { root.windowInsetsController?.setSystemBarsAppearance(light, light) }
        }
        root.addView(header); root.addView(search); root.addView(status); root.addView(scroll, LayoutParams(-1, 0, 1f)); root.addView(dock)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { if (!managing && selected == null) list() }
        })
        composer.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val draft = drafts[selected] ?: return
                if (s.isNullOrEmpty() && !draft.explicit && draft.mid != null) {
                    draft.mid = null
                    showQuote()
                }
            }
        })
        scroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (selected != null && oldBottom > oldTop && scroll.scrollY + oldBottom - oldTop >= body.height - dp(8)) {
                scroll.scrollTo(0, (body.height - bottom + top).coerceAtLeast(0))
            }
        }
        root.viewTreeObserver.addOnPreDrawListener {
            selected?.let { k ->
                if (restoreScroll) {
                    scroll.scrollTo(0, drafts[k]?.scroll ?: body.height)
                    restoreScroll = false
                }
                if (root.hasWindowFocus() && unreadBubbles.isNotEmpty()) markVisible(k)
            }
            true
        }
        status.setOnClickListener { showSheet(label(status.text.toString()).apply { pad(16, 16) }) }
    }

    private fun key(entry: ChatEntry) = Key(entry.pair, entry.message.threadId?.let { "agent:$it" } ?: "message:${entry.mid}")
    private fun List<ChatEntry>.incoming() = lastOrNull { !it.outgoing }
    private fun List<ChatEntry>.title() = incoming()?.let { it.message.from ?: "Untitled task" } ?: "Saved reply"
    private fun target(): ChatEntry? {
        val k = selected ?: return null
        val entries = threads[k] ?: return null
        val pinned = drafts[k]?.mid ?: return entries.incoming()
        return entries.find { !it.outgoing && it.mid == pinned }
    }
    private fun remember() {
        val k = selected ?: return
        val draft = drafts.getOrPut(k) { Draft() }
        draft.text = composer.text.toString()
        if (!draft.explicit) draft.mid = if (draft.text.isEmpty()) null else target()?.mid
        if (!restoreScroll) draft.scroll = scroll.scrollY.takeIf { it + scroll.height < body.height - dp(8) }
    }
    fun sent(entry: ChatEntry) {
        val k = key(entry)
        drafts.remove(k)
        if (selected == k) { composer.setText(""); scroll.scrollTo(0, body.height) }
    }
    fun update(history: List<ChatEntry>, confirmed: Boolean) {
        remember()
        paired = confirmed
        val inbound = history.filterNot { it.outgoing }.associate { (it.pair to it.mid) to key(it) }
        val grouped = linkedMapOf<Key, MutableList<ChatEntry>>()
        for (entry in history.asReversed()) {
            val k = if (entry.outgoing) inbound[entry.pair to entry.message.replyTo] ?: Key(entry.pair, "sent:${entry.mid}") else key(entry)
            grouped.getOrPut(k) { mutableListOf() }.add(entry)
        }
        threads = grouped.mapValues { it.value.asReversed() }
        drafts.keys.retainAll(threads.keys)
        if (selected !in threads) selected = null
        render()
    }
    fun clear() {
        locked = true; sheet?.dismiss(); drafts.clear(); unreadBubbles.clear(); threads = emptyMap(); selected = null
        composer.setText(""); body.removeAllViews(); dock.removeAllViews(); header.removeAllViews(); search.visibility = View.GONE
    }
    fun stop() { sheet?.dismiss() }
    fun back(): Boolean {
        if (selected == null && !managing) return false
        if (!locked) open(null)
        return true
    }
    private fun open(k: Key?, machines: Boolean = false) {
        remember(); sheet?.dismiss()
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
        root.requestFocus(); selected = k; managing = machines; render()
    }
    private fun render() {
        unreadBubbles.clear()
        restoreScroll = selected != null
        (composer.parent as? LinearLayout)?.removeAllViews()
        header.removeAllViews(); body.removeAllViews(); dock.removeAllViews(); scroll.scrollTo(0, 0)
        val k = selected
        val entries = threads[k]
        scroll.tag = if (k == null) "list" else "timeline"
        search.visibility = if (k == null && !managing) View.VISIBLE else View.GONE
        if (k != null || managing) header.addView(action("←", "back", "Back to messages") { back() })
        if (entries != null) {
            val title = column().apply {
                addView(label(entries.title() + "  ▾", 18, ink, true).clip()); addView(label(entries.last().label, 13, muted).clip())
                minimumHeight = dp(56); gravity = Gravity.CENTER_VERTICAL; tag = "switch"
                setOnClickListener { if (!locked) switcher() }
            }
            header.addView(title, weight())
        } else header.addView(label(if (managing) "Machines" else "Messages", 26, ink, true).apply { pad(4, 12) }, weight())
        if (!managing) {
            if (paired) header.addView(action("↻", "refresh", "Refresh inbox", refresh))
            if (k == null) header.addView(action("⋮", "machines", "Manage machines") { open(null, true) })
        }
        if (threads.values.any { rows -> rows.any { it.pending } }) dock.addView(action("Retry saved submission", "retry", click = retry))
        when {
            managing -> body.addView(settings)
            k != null && entries != null -> timeline(k, entries)
            else -> list()
        }
    }
    private fun list() {
        body.removeAllViews()
        val query = search.text.toString().trim()
        for ((k, entries) in threads) {
            if (entries.title().contains(query, true) || entries.last().label.contains(query, true) || entries.any { it.message.text.contains(query, true) })
                body.addView(summary(k, entries))
        }
        if (body.childCount == 0) {
            val prompt = when {
                threads.isNotEmpty() -> "No matching conversations"
                paired -> "Tap refresh to check for messages."
                else -> "Pair your editor to start receiving messages."
            }
            body.addView(label(prompt, 17, muted).apply { pad(16, 40); gravity = Gravity.CENTER })
            if (!paired) body.addView(action("Manage machines", "setup") { open(null, true) })
        }
    }
    private fun summary(k: Key, entries: List<ChatEntry>) = row().apply {
        val latest = entries.last(); val draft = drafts[k]?.text.orEmpty()
        val preview = when {
            draft.isNotEmpty() -> "Draft: $draft"
            latest.pending -> "Pending: ${latest.message.text}"
            latest.outgoing -> "You: ${latest.message.text}"
            else -> latest.message.text
        }
        tag = "thread:${entries.incoming()?.mid ?: latest.mid}"; pad(4, 14)
        val name = entries.title()
        val initial = name.substring(0, name.offsetByCodePoints(0, 1)).uppercase()
        addView(label(initial, 18, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; background = shape(colors[Math.floorMod(k.hashCode(), colors.size)], 24)
        }, dp(46), dp(46))
        addView(column().apply {
            pad(12, 0); addView(label(name, 17, ink, true).clip()); addView(label(latest.label, 13, accent).clip())
            addView(label(preview.replace('\n', ' '), 15, muted).clip())
        }, weight())
        val unread = entries.count { it.unread }
        if (unread > 0) addView(label(unread.toString(), 13, Color.WHITE, true).apply { background = shape(teal); pad(9, 4) })
        setOnClickListener { if (!locked) open(k) }
    }
    private fun showSheet(content: View) {
        sheet = Dialog(activity).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window!!.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setContentView(ScrollView(activity).apply { setBackgroundColor(paper); addView(content) })
            show(); window!!.setGravity(Gravity.BOTTOM); window!!.setLayout(-1, -2)
        }
    }
    private fun switcher() {
        remember()
        showSheet(column().apply {
            pad(16, 16); addView(label("Conversations", 20, ink, true))
            for ((k, entries) in threads) addView(summary(k, entries))
        })
    }
    private fun markVisible(k: Key) {
        val visible = unreadBubbles.filterValues { it.getGlobalVisibleRect(android.graphics.Rect()) }.keys
        if (visible.isEmpty()) return
        unreadBubbles.keys.removeAll(visible)
        threads = threads + (k to threads.getValue(k).map { if (it.unread && it.mid in visible) it.copy(unread = false) else it })
        read(k.pair, visible)
    }
    private fun timeline(k: Key, entries: List<ChatEntry>) {
        val originals = entries.filterNot { it.outgoing }.associateBy { it.mid }
        for (entry in entries) {
            val out = entry.outgoing
            val bubble = column().apply {
                background = shape(if (out) teal else surface); pad(15, 10)
                if (out) originals[entry.message.replyTo]?.let {
                    addView(label("↪ ${it.message.text}", 13, Color.rgb(195, 242, 232)).clip())
                }
                addView(label(entry.message.text, 16, if (out) Color.WHITE else ink).apply { setTextIsSelectable(true) })
            }
            val line = column().apply {
                gravity = if (out) Gravity.END else Gravity.START
                setPadding(if (out) dp(42) else 0, dp(8), if (out) 0 else dp(42), 0)
                addView(bubble, LayoutParams(-2, -2))
                if (out) addView(label(if (entry.pending) "Pending" else "Submitted", 12, muted).apply { pad(4, 4) }, -2, -2)
                else addView(action("Reply", "reply:${entry.mid}") {
                    drafts.getOrPut(k) { Draft() }.apply { mid = entry.mid; explicit = true }
                    showQuote(); composer.requestFocus()
                    composer.post {
                        if (composer.hasFocus()) activity.getSystemService(InputMethodManager::class.java)?.showSoftInput(composer, 0)
                    }
                }, -2, -2)
            }
            if (entry.unread) unreadBubbles[entry.mid] = bubble
            body.addView(line)
        }
        val draft = drafts.getOrPut(k) { Draft() }
        if (entries.incoming() != null) {
            composer.setText(draft.text); composer.setSelection(draft.text.length); showQuote()
            dock.addView(quote)
            dock.addView(row().apply {
                addView(composer, weight().apply { marginEnd = dp(8) }); addView(send, dp(48), dp(48))
            })
            send.isEnabled = threads.none { (id, rows) -> id.pair == k.pair && rows.any { it.pending } }
        }
    }
    private fun showQuote() {
        quote.text = "↪ ${target()?.message?.text.orEmpty()}"
        quote.setOnClickListener {
            drafts[selected]?.apply { mid = null; explicit = false }
            showQuote()
        }
    }
}
