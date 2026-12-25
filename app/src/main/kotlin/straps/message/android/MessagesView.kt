package straps.message.android

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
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
import straps.message.SessionEntry


internal class MessagesView(
    private val activity: Activity, dark: Boolean, private val refresh: () -> Unit, private val retry: () -> Unit,
    private val submit: (Outgoing) -> Unit, private val read: (String, Set<String>) -> Unit
) {
    private data class Draft(var text: String = "", var mid: String? = null, var explicit: Boolean = false, var scroll: Int? = null)
    private val drafts = mutableMapOf<ConversationKey, Draft>()
    private var threads = emptyMap<ConversationKey, Conversation>()
    private var inbound = emptyMap<Pair<String, String>, ConversationKey>()
    private var offered: SessionEntry? = null
    private var selected: ConversationKey? = null
    private var managing = false
    private var paired = false
    private var sheet: Dialog? = null
    private var reviewing: Pair<ConversationKey, String>? = null
    private var historySize = 0
    private var roster = emptyList<SessionEntry>()
    private var rosterTime = 0L
    private val paper = Color.parseColor(if (dark) "#141426" else "#F4F3FC")
    private val surface = Color.parseColor(if (dark) "#25253E" else "#FFFFFF")
    private val ink = Color.parseColor(if (dark) "#F6F4FF" else "#211F3D")
    private val muted = Color.parseColor(if (dark) "#C2BFD9" else "#585670")
    private val accent = Color.parseColor(if (dark) "#C4B8FF" else "#5142B6")
    private val lavender = Color.parseColor(if (dark) "#373259" else "#E8E4FF")
    private val mint = Color.parseColor(if (dark) "#173F40" else "#D2F7EB")
    private val indigo = Color.rgb(80, 65, 182)
    private val colors = listOf("#7051B5", "#156A84", "#A44951", "#126956", "#924975").map { Color.parseColor(it) }
    private val markdown = MarkdownBlocks(activity, ink, accent, lavender, ::showLink)
    private val parsed = mutableMapOf<String, List<Block>>()
    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun shape(color: Int, radius: Int = 18) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun pressable(color: Int, radius: Int = 18) = RippleDrawable(
        ColorStateList.valueOf(Color.argb(54, 156, 145, 255)), shape(color, radius), null)
    private fun bubbleShape(color: Int, mine: Boolean) = shape(color).apply {
        val tip = if (mine) 4 else 6
        cornerRadii = FloatArray(8) { dp(if (it == tip || it == tip + 1) 5 else 20).toFloat() }
    }
    private fun View.pad(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))
    private fun weight() = LayoutParams(0, -2, 1f)
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun label(value: String, size: Int = 15, color: Int = ink, bold: Boolean = false) = TextView(activity).apply {
        text = value; textSize = size.toFloat(); setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    }
    private fun critter(face: String, size: Int) = label(face, size, accent, true).apply {
        gravity = Gravity.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        typeface = Typeface.MONOSPACE; pad(4, 8)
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
        setTextColor(ink); setHintTextColor(muted); textSize = 16f; background = shape(surface, 24); pad(16, 11)
        minimumHeight = dp(48)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }
    val root = column().apply { setBackgroundColor(paper); isFocusableInTouchMode = true }
    val settings = column()
    val pairs = column()
    val status = label("", 13, muted).apply { tag = "status"; pad(6, 6); maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    private val header = row()
    private var families = Families(threads)
    private val drawer = column()
    private var expanded: ConversationKey? = null
    private val body = column()
    private val scroll = ScrollView(activity).apply { addView(body); isSaveEnabled = false }
    private var restoreScroll = false
    private val unreadBubbles = mutableMapOf<String, View>()
    private val search = field("Search conversations")
    private val quote = label("", 13, accent).clip().apply {
        tag = "quote"; pad(14, 6); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; background = pressable(lavender)
    }
    private val composer = field("Message…").apply {
        tag = "composer"; inputType = inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE; maxLines = 4
    }
    private val send = action("↑", "send", "Send message") {
        val k = selected ?: return@action
        val outgoing = Conversations.compose(k.pair, offered, target(), composer.text.toString(), System.currentTimeMillis(), threads[k]?.events?.isNotEmpty() == true)
        if (outgoing != null) submit(outgoing)
        else if (SessionEvents.reserved(composer.text.toString())) status.text = "Reserved message prefix"
        else if (offered != null) status.text = "The session list is more than 2 hours old; refresh before sending"
    }.apply { background = pressable(indigo, 24); setTextColor(Color.WHITE); gravity = Gravity.CENTER; pad(0, 0) }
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

    private fun live(session: SessionEntry) = Conversations.live(session, System.currentTimeMillis())
    private fun Conversation.listing(): String? = session?.let { Conversations.listing(it, System.currentTimeMillis()) }
    private fun Conversation.subtitle() = listOfNotNull(label(), listing()).joinToString(" · ")
    private fun target(): ChatEntry? {
        val k = selected ?: return null
        val conversation = threads[k] ?: return null
        val pinned = drafts[k]?.mid ?: return conversation.incoming()
        return conversation.rows.find { !it.outgoing && it.mid == pinned }
    }
    private fun remember() {
        val k = selected ?: return
        val draft = drafts.getOrPut(k) { Draft() }
        if (composer.parent != null) {
            draft.text = composer.text.toString()
            if (!draft.explicit) draft.mid = if (draft.text.isEmpty()) null else target()?.mid
        }
        if (!restoreScroll) draft.scroll = scroll.scrollY.takeIf { it + scroll.height < body.height - dp(8) }
    }
    fun sent(outgoing: Outgoing) {
        if (outgoing.text.startsWith(SessionEvents.ANSWER)) { sheet?.dismiss(); return }
        val k = outgoing.threadId?.let { Conversations.sessionKey(outgoing.pair, it) } ?: inbound[outgoing.pair to outgoing.replyTo] ?: return
        drafts.remove(k)
        if (selected == k) { composer.setText(""); scroll.scrollTo(0, body.height) }
    }
    fun canPoll() = paired && !managing
    fun openNotification(key: ConversationKey): Boolean {
        if (locked || key !in threads) return false
        open(key)
        return true
    }
    fun refresh(history: List<ChatEntry>, sessions: List<SessionEntry>) {
        val now = System.currentTimeMillis()
        if (historySize != history.size || roster != sessions || sessions.any { Conversations.live(it, rosterTime) != Conversations.live(it, now) }) {
            update(history, sessions, paired)
        }
    }
    fun update(history: List<ChatEntry>, sessions: List<SessionEntry>, confirmed: Boolean) {
        val focus = composer.hasFocus()
        val cursor = composer.selectionStart
        historySize = history.size
        roster = sessions
        rosterTime = System.currentTimeMillis()
        remember()
        paired = confirmed
        inbound = Conversations.inbound(history)
        threads = Conversations.group(history, sessions, inbound)
        families = Families(threads)
        drafts.keys.retainAll(threads.keys)
        if (selected !in threads) selected = null
        reviewing?.let { (k, mid) -> if (threads[k]?.prompt(mid) == null) sheet?.dismiss() }
        render()
        if (focus && composer.parent != null) {
            composer.requestFocus()
            composer.setSelection(cursor.coerceIn(0, composer.length()))
        }
    }
    fun clear() {
        locked = true; sheet?.dismiss(); drafts.clear(); parsed.clear(); unreadBubbles.clear(); threads = emptyMap(); selected = null
        drawer.removeAllViews(); expanded = null; families = Families(threads)
        composer.setText(""); body.removeAllViews(); dock.removeAllViews(); header.removeAllViews(); search.visibility = View.GONE
    }
    fun stop() { sheet?.dismiss() }
    fun back(): Boolean {
        if (selected == null && !managing) return false
        if (!locked) open(families.parents[selected])
        return true
    }
    private fun open(k: ConversationKey?, machines: Boolean = false) {
        remember(); sheet?.dismiss()
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(root.windowToken, 0)
        expanded = null
        root.requestFocus(); selected = k; managing = machines; render()
    }
    private fun render() {
        unreadBubbles.clear()
        offered = null
        restoreScroll = selected != null
        (composer.parent as? LinearLayout)?.removeAllViews()
        header.removeAllViews(); body.removeAllViews(); dock.removeAllViews(); scroll.scrollTo(0, 0)
        val k = selected
        val conversation = threads[k]
        scroll.tag = if (k == null) "list" else "timeline"
        search.visibility = if (k == null && !managing) View.VISIBLE else View.GONE
        drawer.removeAllViews()
        if (drawer.parent == null) root.addView(drawer, 1)
        if (k != null || managing) header.addView(action("←", "back", if (k in families.parents) "Back to parent" else "Back to messages") { back() })
        if (conversation != null) {
            val title = column().apply {
                addView(label(conversation.title() + "  ▾", 18, ink, true).clip())
                val parent = threads[families.parents[k]]?.title() ?: conversation.subagent?.title
                addView(label(parent?.let { "↳ $it · ${conversation.label()}" } ?: conversation.subtitle(), 13, muted).clip())
                minimumHeight = dp(56); gravity = Gravity.CENTER_VERTICAL; tag = "switch"
                setOnClickListener { if (!locked) switcher() }
            }
            header.addView(title, weight())
        } else {
            header.addView(label(if (managing) "Machines" else "Messages", 25, ink, true).clip().apply { pad(4, 12) }, weight())
            if (!managing) header.addView(critter("⟦•╹•⟧", 16))
        }
        if (!managing) {
            if (paired) header.addView(action("↻", "refresh", "Refresh inbox", refresh))
            if (k == null) header.addView(action("⋮", "machines", "Manage machines") { open(null, true) })
        }
        if (threads.values.any { c -> c.rows.any { it.pending } }) dock.addView(action("Retry saved submission", "retry", click = retry))
        when {
            managing -> body.addView(settings)
            k != null && conversation != null -> timeline(k, conversation)
            else -> list()
        }
    }
    private fun list() {
        body.removeAllViews()
        val query = search.text.toString().trim()
        for (k in families.roots()) {
            if ((listOf(k) + families.descendants(k)).any { id ->
                val chat = threads.getValue(id)
                chat.title().contains(query, true) || chat.label().contains(query, true) ||
                    chat.rows.any { chat.preview(it).contains(query, true) }
            }) body.addView(summary(k, threads.getValue(k)))
        }
        if (body.childCount == 0) {
            val prompt = when {
                threads.isNotEmpty() -> "No matching conversations"
                paired -> "Waiting for messages. Tap refresh to check now."
                else -> "Pair your editor to start receiving messages."
            }
            body.addView(critter(when {
                threads.isNotEmpty() -> "╮⟦•╸•⟧╭"
                paired -> "⟦-╻-⟧ zz"
                else -> "⟦^╹^⟧╯"
            }, 30).apply { setPadding(0, dp(40), 0, 0) })
            body.addView(label(prompt, 17, muted).apply { pad(16, 16); gravity = Gravity.CENTER })
            if (!paired) body.addView(action("Manage machines", "setup") { open(null, true) })
        }
    }
    private fun requests(k: ConversationKey) = threads.getValue(k).let { chat -> chat.rows.count { chat.prompt(it.mid) != null } }

    private fun subagents(k: ConversationKey) {
        drawer.removeAllViews()
        val children = families.descendants(k)
        if (children.isEmpty()) return
        val now = System.currentTimeMillis()
        val working = children.count { families.status(it, now) == "working" }
        val openCount = children.sumOf { requests(it) }
        val count = if (children.size == 1) "1 subagent" else "${children.size} subagents"
        val detail = if (openCount == 0) "" else " · $openCount open"
        val arrow = if (expanded == k) "▴" else "▾"
        drawer.addView(action("⟦•╹•⟧  $count · $working working$detail  $arrow", "subagents") {
            expanded = if (expanded == k) null else k
            subagents(k)
        }.apply { background = pressable(if (openCount > 0) mint else lavender) })
        if (expanded != k) return
        val items = column()
        for (id in children) {
            val chat = threads.getValue(id)
            val parent = families.parents[id]
            val prefix = if (parent == k) "" else "↳ ${threads[parent]?.title()} · "
            val unread = chat.rows.count { it.unread }
            val pending = requests(id)
            val details = listOfNotNull(families.status(id, now), "$pending open".takeIf { pending > 0 }, "$unread unread".takeIf { unread > 0 })
            items.addView(column().apply {
                tag = "child:${id.id}"; background = pressable(surface); pad(14, 8); minimumHeight = dp(48)
                addView(label(prefix + chat.title(), 15, ink, true).clip())
                addView(label(details.joinToString(" · "), 13, accent))
                setOnClickListener { if (!locked) open(id) }
            })
        }
        drawer.addView(object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = (root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) / 4
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            }
        }.apply { addView(items) })
    }
    private fun summary(k: ConversationKey, conversation: Conversation) = row().apply {
        val latest = conversation.rows.lastOrNull(); val draft = drafts[k]?.text.orEmpty()
        val preview = when {
            draft.isNotEmpty() -> "Draft: $draft"
            latest == null -> conversation.listing().orEmpty()
            latest.pending -> "Pending · ${conversation.display(latest)}"
            else -> conversation.preview(latest)
        }
        tag = "thread:${conversation.incoming()?.mid ?: latest?.mid ?: k.id}"; pad(12, 14)
        layoutParams = LayoutParams(-1, -2).apply { topMargin = dp(8) }
        background = pressable(surface)
        val name = conversation.title()
        val initial = name.substring(0, name.offsetByCodePoints(0, 1)).uppercase()
        addView(label(initial, 18, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; background = shape(colors[Math.floorMod(k.hashCode(), colors.size)], 16)
        }, dp(46), dp(46))
        addView(column().apply {
            pad(12, 0); addView(label(name, 17, ink, true).clip()); addView(label(conversation.subtitle(), 13, accent).clip())
            val children = families.descendants(k)
            if (children.isNotEmpty()) {
                val openCount = children.sumOf { requests(it) }
                addView(label("⟦•╹•⟧ ${children.size} · $openCount open", 13, accent, openCount > 0))
            }
            addView(label(preview.replace('\n', ' '), 15, muted).clip())
        }, weight())
        val unread = (listOf(k) + families.descendants(k)).sumOf { id -> threads.getValue(id).rows.count { it.unread } }
        if (unread > 0) addView(label(unread.toString(), 13, ink, true).apply { background = shape(mint); pad(9, 4) })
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
    private fun showLink(destination: String) = showSheet(column().apply {
        pad(16, 16)
        addView(label(destination, 16).apply { tag = "destination"; setTextIsSelectable(true) })
        addView(action("Open in browser", "open-link") {
            sheet?.dismiss()
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(destination).normalizeScheme()).addCategory(Intent.CATEGORY_BROWSABLE)
            try { activity.startActivity(view) }
            catch (_: ActivityNotFoundException) { status.text = "No browser can open this link" }
        })
    })
    private fun switcher() {
        remember()
        showSheet(column().apply {
            pad(16, 16); addView(label("Conversations", 20, ink, true))
            for (k in families.roots()) addView(summary(k, threads.getValue(k)))
        })
    }
    private fun markVisible(k: ConversationKey) {
        val visible = unreadBubbles.filterValues { it.getGlobalVisibleRect(android.graphics.Rect()) }.keys
        if (visible.isEmpty()) return
        unreadBubbles.keys.removeAll(visible)
        val conversation = threads.getValue(k)
        threads = threads + (k to conversation.copy(rows = conversation.rows.map { if (it.unread && it.mid in visible) it.copy(unread = false) else it }))
        read(k.pair, visible.flatMap { conversation.sources[it] ?: setOf(it) }.toSet())
    }
    private fun review(k: ConversationKey, entry: ChatEntry) {
        val conversation = threads[k] ?: return
        val prompt = conversation.prompt(entry.mid) ?: return
        val content = column().apply {
            pad(16, 16)
            addView(label("${conversation.label()} · ${conversation.title()}", 16, accent, true))
            addView(label(requireNotNull(conversation.heading(entry)), 20, ink, true).apply { pad(0, 10) })
            addView(label(conversation.display(entry), 16).apply { setTextIsSelectable(true) })
        }
        fun answer(index: Int? = null, text: String? = null) {
            if (selected != k || threads[k]?.prompt(entry.mid) != prompt) return
            val outgoing = prompt.answer(entry, index, text)
            if (outgoing == null || outgoing.text.toByteArray().size > 8192) {
                content.addView(label("Enter a nonblank answer that fits in an 8192-byte message."))
            } else submit(outgoing)
        }
        prompt.choices.forEachIndexed { i, choice ->
            content.addView(action("${i + 1}. $choice", "choice:${i + 1}") { answer(i + 1) })
        }
        if (prompt.free) {
            val input = field("Answer…").apply { inputType = inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
            content.addView(input)
            content.addView(action("Send answer", "answer") { answer(text = input.text.toString()) })
        }
        reviewing = k to entry.mid
        showSheet(content)
        sheet?.setOnDismissListener { reviewing = null }
    }
    private fun timeline(k: ConversationKey, conversation: Conversation) {
        subagents(k)
        val entries = conversation.rows
        parsed.keys.retainAll(entries.map { conversation.display(it) }.toSet())
        val originals = entries.filterNot { it.outgoing }.associateBy { it.mid }
        for (entry in entries) {
            val out = entry.outgoing
            val mine = conversation.mine(entry)
            val kind = conversation.kind(entry)
            val heading = conversation.heading(entry)
            val bubble = column().apply {
                background = bubbleShape(when {
                    mine -> indigo
                    kind == "question" -> mint
                    kind == "permission" -> lavender
                    else -> surface
                }, mine)
                pad(15, 11)
                if (out) originals[entry.message.replyTo]?.let {
                    addView(label("↪ ${conversation.preview(it)}", 13, Color.rgb(226, 222, 255)).clip())
                }
                if (heading != null) {
                    val icon = when (kind) { "permission" -> "!"; "question" -> "?"; "agent" -> "✦"; else -> "✓" }
                    addView(label("$icon  $heading", 14, ink, true).apply {
                        if (kind == "agent") { background = shape(lavender); pad(10, 4) }
                    }, -2, -2)
                }
                val text = conversation.display(entry)
                if (text.isNotEmpty() && conversation.markdown(entry)) {
                    parsed.getOrPut(text) { Markdown.parse(text) }.forEachIndexed { i, block ->
                        val speaker = if (i == 0 && kind == "assistant") "Assistant: " else null
                        val gap = if (i > 0) 8 else if (heading != null) 5 else 0
                        addView(markdown.view(block, speaker), LayoutParams(-2, -2).apply { topMargin = dp(gap) })
                    }
                } else if (text.isNotEmpty()) addView(label(text, 16, if (mine) Color.WHITE else ink).apply {
                    setTextIsSelectable(true); setLineSpacing(0f, 1.08f)
                    if (heading != null) setPadding(0, dp(5), 0, 0)
                    if (mine) contentDescription = "You: $text"
                })
                if (!out && conversation.prompt(entry.mid) != null) {
                    addView(action("Review and answer", "review:${entry.mid}") { review(k, entry) }.apply {
                        background = pressable(indigo, 24); setTextColor(Color.WHITE)
                        isEnabled = threads.none { (id, c) -> id.pair == k.pair && c.rows.any { it.pending } }
                        alpha = if (isEnabled) 1f else 0.55f
                        layoutParams = LayoutParams(-1, -2).apply { topMargin = dp(10) }
                    })
                }
            }
            val line = column().apply {
                gravity = if (mine) Gravity.END else Gravity.START
                setPaddingRelative(if (mine) dp(38) else 0, dp(8), if (mine) 0 else dp(38), 0)
                addView(bubble, LayoutParams(-2, -2))
                if (out) addView(label(if (entry.pending) "Pending" else "Submitted", 12, muted).apply { pad(4, 4) }, -2, -2)
                else if (conversation.subagent == null) addView(action("Reply", "reply:${entry.mid}") {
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
        if (conversation.subagent != null) {
            if (draft.text.isNotEmpty()) {
                body.addView(label("Unsent draft · Select text to copy", 13, muted).apply { pad(12, 8) })
                body.addView(label(draft.text, 16).apply { pad(12, 8); setTextIsSelectable(true) })
            }
            return
        }
        offered = conversation.session?.takeIf(::live)
        if (conversation.incoming() != null || offered != null) {
            composer.setText(draft.text); composer.setSelection(draft.text.length); showQuote()
            dock.addView(quote, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            dock.addView(row().apply {
                addView(composer, weight().apply { marginEnd = dp(8) }); addView(send, dp(48), dp(48))
            })
            send.isEnabled = threads.none { (id, c) -> id.pair == k.pair && c.rows.any { it.pending } }
        }
    }
    private fun showQuote() {
        quote.visibility = if (target() == null) View.GONE else View.VISIBLE
        quote.text = "↪ ${target()?.let { threads[selected]?.preview(it) }.orEmpty()}"
        quote.setOnClickListener {
            drafts[selected]?.apply { mid = null; explicit = false }
            showQuote()
        }
    }
}
