package straps.message.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.content.res.Configuration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import straps.message.AppSecrets
import straps.message.EndpointClient
import straps.message.EndpointStore
import straps.message.HttpSlots
import straps.message.PairEntry
import straps.message.PairingProtocol
import straps.message.PairingSession
import straps.message.SessionState
import straps.message.Snapshot
import java.security.SecureRandom
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object {
        private const val IMPORT = 1
        private const val SCAN = 2
        private const val COPIED = "Check value copied. Paste it on the relay approval page."
        private const val NO_BROWSER = "Check value copied, but no browser is available to open the relay approval page."
        private val worker = Executors.newSingleThreadExecutor()
        private val pairingWorker = Executors.newSingleThreadExecutor()
        @Volatile private var client: EndpointClient? = null
        private var records: SqliteRecords? = null
        @Volatile private var application: Context? = null
        private val failures = java.util.concurrent.ConcurrentHashMap<String, Exception>()
        private val polledPairs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        private val poller = Poller(::polled, ::held, ::turn, ::failed)
        private val machines = LiveMachines({ !viewing() }) { pairing ->
            val endpoint = client!!
            LiveMachine(endpoint.stats(pairing), { endpoint.watch(pairing.pair, it) }, failed = { storageLost(endpoint) })
        }
        @Volatile private var restartRequired = false
        private var pendingUri: Uri? = null
        private var pendingBytes: ByteArray? = null
        private var pendingCode: Pair<String, ByteArray>? = null
        @Volatile private var session: PairingSession? = null
        @Volatile private var sessionState: SessionState? = null
        @Volatile private var visible = java.lang.ref.WeakReference<MainActivity>(null)

        private fun endpoint(context: Context): EndpointClient {
            client?.let { return it }
            val app = context.applicationContext
            val storage = WrappedState(app)
            val rows = records ?: SqliteRecords(app).also { records = it }
            return EndpointClient(object : EndpointStore {
                override fun load(): ByteArray? = storage.load()
                override fun save(state: ByteArray) = storage.save(state)
            }, rows).also { endpoint ->
                require(endpoint.pairs().all { it.pairing.role == "app" })
                application = app
                client = endpoint
            }
        }

        private fun confirmed(endpoint: EndpointClient) = endpoint.pairs().filter { it.confirmed }.map { it.pairing.pair }.toSet()

        private fun pairing(): Boolean {
            val state = sessionState
            return session != null && state !is SessionState.Failed && state !is SessionState.Paired
        }

        private fun polled(): Set<String> {
            val endpoint = client
            if (endpoint == null || restartRequired || (visible.get() == null && !LiveRefresh.running)) return emptySet()
            return runCatching { confirmed(endpoint) }.getOrDefault(emptySet())
        }

        private fun held(): Boolean {
            val activity = visible.get()
            return restartRequired || if (activity == null) pairing() else session != null || activity.confirming || activity.messages.screen == Screen.SETTINGS
        }

        private fun viewing() = !held() && visible.get()?.messages?.screen == Screen.MACHINES

        private fun storageLost(endpoint: EndpointClient) {
            if (client !== endpoint || runCatching { endpoint.pairs() }.isSuccess) return
            restartRequired = true
            visible.get()?.let { activity -> activity.runOnUiThread { if (!activity.isDestroyed) activity.showRestartRequired() } }
        }

        private fun turn(pair: String): Boolean {
            val endpoint = client ?: return false
            val app = application ?: return false
            try {
                val refreshed = InboxRefresh.turn(endpoint, pair, 8, polledPairs) { key, title -> if (visible.get() == null) runCatching { InboxAlerts.post(app, key, title) } }
                val turn = refreshed.turn
                val activity = visible.get()
                if (turn.changed && activity != null) activity.update("", automatic = true, taken = refreshed.snapshot)
                if (turn.changed && activity == null) refreshed.snapshot?.let { runCatching { InboxAlerts.clearRead(app, it.history) } }
                if (turn.dropped > 0) activity?.dropped(pair, turn.dropped)
                turn.error?.let { throw it }
                return turn.fresh.isNotEmpty()
            } catch (error: Exception) {
                storageLost(endpoint)
                throw error
            }
        }

        private fun failed(pair: String, error: Exception?) {
            val before = if (error == null) failures.remove(pair) else failures.put(pair, error)
            if (before?.let(::reason) != error?.let(::reason)) visible.get()?.reportFailures()
        }

        internal fun pollRoutes() = worker.execute { poller.sync() }

        internal fun live(context: Context) {
            val app = context.applicationContext
            worker.execute {
                runCatching { endpoint(app) }
                poller.sync()
            }
        }

        internal fun background(context: Context, active: () -> Boolean, done: () -> Unit) {
            val app = context.applicationContext
            fun eligible() = active() && !restartRequired && visible.get() == null && !pairing()
            worker.execute {
                try {
                    if (eligible()) {
                        val endpoint = endpoint(app)
                        for (pair in confirmed(endpoint)) {
                            var turns = 0
                            while (eligible() && turns++ < 8) {
                                val turn = runCatching { InboxRefresh.turn(endpoint, pair, null, polledPairs) { key, title -> runCatching { InboxAlerts.post(app, key, title) } }.turn }.getOrNull()
                                if (turn == null || !turn.more || turn.error != null) break
                            }
                        }
                        runCatching { InboxAlerts.clearRead(app, endpoint.history()) }
                    }
                } catch (_: Exception) {
                } finally {
                    client?.let { if (runCatching { it.pairs() }.isFailure) restartRequired = true }
                    Handler(Looper.getMainLooper()).post { done() }
                }
            }
        }
    }
    private lateinit var status: TextView
    private lateinit var inbox: LinearLayout
    private lateinit var messages: MessagesView
    private lateinit var importButton: Button
    private lateinit var pairButton: Button
    private val controls = mutableListOf<Button>()
    private lateinit var periodic: Button
    private lateinit var live: Button
    private lateinit var alerts: Button
    private val preferences by lazy { getSharedPreferences("refresh", MODE_PRIVATE) }
    private var knownPairs = emptyList<PairEntry>()
    private var target: ConversationKey? = null
    private var busy = true
    private var ready = false
    @Volatile private var foreground = false
    @Volatile private var confirming = false
    private var confirmation: AlertDialog? = null
        set(value) { field = value; confirming = value != null }
    private var sessionDialog: AlertDialog? = null
    private var shownState: SessionState? = null
    private val newest = Newest()

    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if (dark) setTheme(android.R.style.Theme_Material_NoActionBar)
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        messages = MessagesView(this, dark, ::refreshInbox, { perform { retryAll() } }, ::submit, ::readMessages, ::showMachines)
        status = messages.status
        status.text = "Opening private state"
        inbox = messages.pairs
        val layout = messages.settings
        pairButton = button(layout, "Pair with machine") { choosePairing() }
        importButton = button(layout, "Import pairing document") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, IMPORT)
        }
        periodic = button(layout, "Periodic refresh") {
            val enable = !preferences.getBoolean("periodic", true)
            if (RefreshSchedule.set(this, enable)) preferences.edit().putBoolean("periodic", enable).apply()
            else status.text = "Android could not change the refresh schedule"
            refreshLabels()
        }
        live = button(layout, "Start live refresh") {
            val service = Intent(this, LiveRefresh::class.java)
            if (LiveRefresh.running) stopService(service)
            else try { startForegroundService(service) } catch (_: RuntimeException) { status.text = "Android could not start live refresh" }
        }
        alerts = button(layout, "Enable notifications") {
            if (Build.VERSION.SDK_INT >= 33 && !InboxAlerts.allowed(this) && !preferences.getBoolean("asked", false)) {
                preferences.edit().putBoolean("asked", true).apply()
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 3)
            } else startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
        }
        target = if (savedInstanceState == null) InboxAlerts.target(intent) else savedInstanceState.getStringArray("pendingConversation")?.let {
            ConversationKey(it[0], it[1])
        }
        layout.addView(inbox)
        setContentView(messages.root)
        controls.forEach { it.isEnabled = false }
        worker.execute {
            try {
                endpoint(applicationContext)
                update("Ready")
            } catch (failure: Exception) { update("State unavailable; no network enabled (${failure.javaClass.simpleName})") }
        }
    }

    private fun refreshLabels() {
        periodic.text = if (preferences.getBoolean("periodic", true)) "Turn off periodic refresh" else "Turn on periodic refresh"
        live.text = if (LiveRefresh.running) "Stop live refresh" else "Start live refresh"
        alerts.text = if (InboxAlerts.allowed(this)) "Notification settings" else "Enable notifications"
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        target?.let { state.putStringArray("pendingConversation", arrayOf(it.pair, it.id)) }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        target = InboxAlerts.target(intent)
        if (target != null && ready) reloadHistory()
    }
    override fun onStart() {
        super.onStart()
        foreground = true
        visible = java.lang.ref.WeakReference(this)
        LiveRefresh.onChange = ::refreshLabels
        if (ready) reloadHistory()
        consumeImport()
        consumeCode()
        renderSession()
        pollRoutes()
        showMachines()
    }
    override fun onResume() {
        super.onResume()
        refreshLabels()
        if (restartRequired) showRestartRequired()
    }
    override fun onStop() {
        messages.stop()
        foreground = false
        if (visible.get() === this) {
            visible = java.lang.ref.WeakReference(null)
            LiveRefresh.onChange = null
        }
        pollRoutes()
        showMachines()
        confirmation?.dismiss()
        confirmation = null
        sessionDialog?.dismiss()
        sessionDialog = null
        shownState = null
        super.onStop()
    }

    private val ticker = Runnable { showMachines() }

    private fun showMachines() {
        status.removeCallbacks(ticker)
        if (visible.get().let { it != null && it !== this }) return
        machines.sync(if (client != null && ready && viewing()) knownPairs.filter { it.confirmed }.map { it.pairing } else emptyList())
        if (!foreground || messages.screen != Screen.MACHINES) return
        messages.live(machines::view)
        status.postDelayed(ticker, LiveMachine.CHECK)
    }

    override fun onBackPressed() {
        if (!messages.back()) super.onBackPressed()
    }

    private fun readMessages(pair: String, ids: Set<String>) {
        worker.execute {
            try {
                client!!.markRead(pair, ids)
                runCatching { InboxAlerts.clearRead(applicationContext, client!!.history()) }
            }
            catch (_: Exception) { restartRequired = true; runOnUiThread { if (!isDestroyed) showRestartRequired() } }
        }
    }

    private fun submit(outgoing: Outgoing) {
        val text = outgoing.text
        if (text != null && (text.isBlank() || text.toByteArray().size > 8192 || '\u0000' in text)) {
            status.text = "Enter a message of 1–8192 bytes without NUL"
            return
        }
        perform {
            val endpoint = client!!
            if (outgoing.type == "session.answer") {
                val thread = Conversations.group(endpoint.history())[Conversations.sessionKey(outgoing.pair, outgoing.thread!!)] ?: return@perform "Request unavailable"
                if (thread.requests().none { it.request() == outgoing.request }) return@perform "Request closed"
            }
            var saved = false
            try {
                endpoint.send(outgoing.pair, outgoing.type, outgoing.thread, outgoing.body())
                saved = true
                if (outgoing.type == "note.reply") "Reply submitted" else "Message submitted"
            } finally {
                if (saved || runCatching { endpoint.pending(outgoing.pair) }.getOrNull() != null) runOnUiThread { messages.sent(outgoing) }
            }
        }
    }

    private fun failureLines() = failures.map { (pair, error) -> "${knownPairs.find { it.pairing.pair == pair }?.label ?: pair}: ${reason(error)}" }.sorted()

    private fun refreshInbox() {
        if (busy || !ready || !foreground || restartRequired) return
        if (session != null) { status.text = "Finish or cancel the pairing first"; return }
        pollRoutes()
        poller.wake()
        reported = failureLines().ifEmpty { listOf("Waiting for messages") }.joinToString("\n")
        status.text = reported
    }

    private var reported: String? = null

    private fun reportFailures() = runOnUiThread {
        val shown = status.text.toString()
        val lines = failureLines()
        if (isDestroyed || busy || session != null || restartRequired || messages.screen == Screen.SETTINGS || shown != (reported ?: "") || lines.isEmpty() && reported == null) return@runOnUiThread
        reported = lines.joinToString("\n").ifEmpty { "Refresh finished" }
        status.text = reported
    }

    private fun dropped(pair: String, count: Int) = runOnUiThread {
        val label = knownPairs.find { it.pairing.pair == pair }?.label ?: pair
        if (!isDestroyed && !busy && session == null && !restartRequired) status.text = "$label: dropped $count envelopes that the app could not read"
    }

    private fun retryAll(): String {
        val failures = client!!.retry().filterValues { it != null }
        val labels = client!!.pairs().associate { it.pairing.pair to it.label }
        return if (failures.isEmpty()) "Retry finished" else "Retry failed; retry saved submission if needed\n" +
            failures.map { (pair, error) -> "${labels[pair] ?: pair}: ${error!!.javaClass.simpleName}" }.joinToString("\n")
    }

    private fun button(layout: LinearLayout, label: String, action: () -> Unit): Button = Button(this).apply {
        messages.style(this, label)
        setOnClickListener { if (!busy && !restartRequired && this@MainActivity.foreground) action() }
        controls.add(this)
        layout.addView(this)
    }

    private fun perform(action: () -> String) {
        if (busy || !ready || !foreground || restartRequired) return
        if (session != null) { status.text = "Finish or cancel the pairing first"; return }
        busy = true
        controls.forEach { it.isEnabled = false }
        messages.locked = true
        status.text = "Working"
        worker.execute {
            try {
                if (!restartRequired && foreground && !isDestroyed) update(action()) else update("Operation cancelled before starting")
            }
            catch (failure: straps.message.PairRefusal) { update("Pairing refused (${failure.message})") }
            catch (failure: Exception) { update("Operation failed (${failure.javaClass.simpleName}); retry saved submission if needed") }
        }
    }

    private fun refresh() = runOnUiThread { if (!busy) { val text = status.text.toString(); worker.execute { update(text) } } }

    private fun reloadHistory() {
        worker.execute { update("", historyOnly = true) }
    }

    private fun openTarget() {
        if (!foreground || !ready || session != null || busy) return
        target?.let { if (!messages.openNotification(it)) status.text = "Conversation no longer available" }
        target = null
    }

    private fun update(message: String, automatic: Boolean = false, historyOnly: Boolean = false, taken: Snapshot? = null) {
        val endpoint = client
        val read = if (restartRequired || endpoint == null) null else try {
            (taken ?: endpoint.snapshot()).also { found -> require(found.pairs.all { it.pairing.role == "app" }) }
        } catch (_: Exception) {
            restartRequired = true
            null
        }
        runOnUiThread {
            val snapshot = read?.let(newest::offer)
            if (isDestroyed) return@runOnUiThread
            if (restartRequired) {
                showRestartRequired()
                return@runOnUiThread
            }
            if (historyOnly) {
                if (!busy && foreground && snapshot != null) {
                    messages.update(snapshot.history, snapshot.pairs.any { it.confirmed })
                    openTarget()
                }
                return@runOnUiThread
            }
            if (automatic) {
                if (!busy && foreground && session == null && snapshot != null) messages.refresh(snapshot.history)
                return@runOnUiThread
            }
            ready = snapshot != null
            busy = false
            if (session == null) status.text = message
            val pairs = snapshot?.pairs.orEmpty()
            val confirmed = pairs.any { it.confirmed }
            knownPairs = pairs
            if (ready) {
                if (!RefreshSchedule.set(this, confirmed && preferences.getBoolean("periodic", true))) status.text = "Android could not schedule refresh"
                if (!confirmed && LiveRefresh.running) stopService(Intent(this, LiveRefresh::class.java))
            }
            controls.forEach { it.isEnabled = ready && confirmed }
            importButton.isEnabled = ready && pairs.size < straps.message.Labels.MAX_PAIRS
            pairButton.isEnabled = ready && session == null && pairs.size < straps.message.Labels.MAX_PAIRS
            consumeImport()
            consumeCode()
            inbox.removeAllViews()
            pairs.filter { it.confirmed }.forEach { pair -> pairHeader(pair) }
            messages.locked = !ready
            if (snapshot == null) messages.clear() else messages.update(snapshot.history, confirmed)
            pollRoutes()
            openTarget()
            showMachines()
        }
    }

    private fun pairHeader(pair: PairEntry) {
        val routes = pair.routes
        val check = routes?.let { PairingProtocol.approvalCheck(it) }
        val checkLine = check?.let { "\nCheck value: $it" }.orEmpty()
        inbox.addView(messages.machine("${pair.label}\n${pair.pairing.origin}\nPair ${pair.pairing.pair}$checkLine"))
        if (routes != null && check != null) inbox.addView(Button(this).apply {
            messages.style(this, "Approve on relay")
            setOnClickListener { if (!busy && !restartRequired) approve(PairingProtocol.approvalLink(pair.pairing.origin, routes), check) }
        })
        inbox.addView(Button(this).apply {
            messages.style(this, "Remove")
            setOnClickListener {
                if (busy || restartRequired || confirmation != null) return@setOnClickListener
                confirmation = secure(AlertDialog.Builder(this@MainActivity)
                    .setTitle("Remove ${pair.label}?")
                    .setMessage("This deletes the pair and its inbox from this phone. Its relay routes stay registered until the relay operator removes them.")
                    .setNegativeButton("Cancel") { _, _ -> confirmation = null }
                    .setOnCancelListener { confirmation = null }
                    .setPositiveButton("Remove") { _, _ ->
                        confirmation = null
                        perform {
                            client!!.removePair(pair.pairing.pair)
                            runCatching { InboxAlerts.clearRead(applicationContext, client!!.history()) }
                            "Pair removed"
                        }
                    }.create())
            }
        })
    }

    private fun approve(link: String, check: String): Boolean {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Straps check value", check))
        return try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))); status.text = COPIED; true }
        catch (_: ActivityNotFoundException) { status.text = NO_BROWSER; false }
    }

    private fun cancelSession(active: PairingSession) {
        active.cancel()
        status.text = "Canceling pairing; waiting for the current relay request to finish"
    }

    private fun secure(dialog: AlertDialog): AlertDialog = dialog.also {
        it.window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        it.show()
    }

    private fun choosePairing() {
        if (session != null || confirmation != null) return
        confirmation = secure(AlertDialog.Builder(this)
            .setTitle("Pair with machine")
            .setMessage("Run straps-message-client pair on the machine, then scan or type the code it shows. Only use a code from a machine you control.")
            .setPositiveButton("Scan") { _, _ -> confirmation = null; startActivityForResult(Intent(this, ScanActivity::class.java), SCAN) }
            .setNeutralButton("Type") { _, _ -> confirmation = null; typeCode() }
            .setNegativeButton("Cancel") { _, _ -> confirmation = null }
            .setOnCancelListener { confirmation = null }
            .create())
    }

    private fun typeCode() {
        val known = knownPairs.map { it.pairing.origin }.distinct()
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 0, 24, 0) }
        val origin = EditText(this).apply {
            hint = "https://relay.example"
            setText(known.firstOrNull() ?: "")
            isSaveEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        val code = EditText(this).apply {
            hint = "Pairing code"
            isSaveEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        layout.addView(origin)
        layout.addView(code)
        confirmation = secure(AlertDialog.Builder(this)
            .setTitle("Type pairing code")
            .setView(layout)
            .setNegativeButton("Cancel") { _, _ -> confirmation = null }
            .setOnCancelListener { confirmation = null }
            .setPositiveButton("Pair") { _, _ ->
                confirmation = null
                val relay = try { PairingProtocol.origin(origin.text.toString()) } catch (_: IllegalArgumentException) {
                    status.text = "Invalid relay origin. Type https:// and the host only, such as https://relay.example, with no path or trailing slash."
                    return@setPositiveButton
                }
                val secret = try { PairingProtocol.decodeCode(code.text.toString()) } catch (error: IllegalArgumentException) {
                    status.text = "Invalid pairing code (${error.message}). Type the 26 characters the machine shows; hyphens are optional."
                    return@setPositiveButton
                }
                pendingCode = relay to secret
                consumeCode()
            }.create())
    }

    private fun consumeCode() {
        val (origin, code) = pendingCode ?: return
        val endpoint = client ?: return
        if (busy || !ready || !foreground || isDestroyed || restartRequired) return
        pendingCode = null
        if (session != null) { status.text = "A pairing is already in progress"; return }
        startSession(endpoint, origin, code)
    }

    private fun startSession(endpoint: EndpointClient, origin: String, code: ByteArray) {
        val exchange = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val created = PairingSession(endpoint, HttpSlots(origin), origin, code, AppSecrets(exchange)) { state ->
            sessionState = state
            poller.confirmed(state)
            if (state is SessionState.Paired) runOnUiThread {
                if (preferences.getBoolean("periodic", true)) RefreshSchedule.set(applicationContext, true)
            }
            visible.get()?.let { activity -> activity.runOnUiThread { activity.renderSession() } }
        }
        session = created
        sessionState = SessionState.Waiting
        pairButton.isEnabled = false
        renderSession()
        pairingWorker.execute { created.run() }
    }

    private fun finishSession(message: String) {
        session = null
        sessionState = null
        status.text = message
        refresh()
    }

    private fun confirmText(state: SessionState.Confirm, now: Long): String = listOfNotNull(
        "Machine: ${state.label}", "Relay: ${state.origin}",
        if (state.knownOrigin) null else "Warning: this relay matches none of your existing pairs.",
        "Pair: ${state.pair}", "Session time left: ${maxOf(0, (state.deadlineMillis - now) / 1000)} s",
        if (now < state.importUntilMillis) null else "Too little time remains to import. Start again with a new code.",
    ).joinToString("\n")

    private fun tick(dialog: AlertDialog, state: SessionState.Confirm) {
        if (sessionDialog !== dialog || !dialog.isShowing) return
        val now = System.nanoTime() / 1_000_000
        dialog.setMessage(confirmText(state, now))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = now < state.importUntilMillis
        status.postDelayed({ tick(dialog, state) }, 1000)
    }

    private fun renderSession() {
        val state = sessionState
        if (!foreground || isDestroyed || state === shownState) return
        sessionDialog?.dismiss()
        sessionDialog = null
        shownState = state
        val active = session ?: return
        if (active.isCanceled && state !is SessionState.Paired && state !is SessionState.Failed) {
            status.text = "Canceling pairing; waiting for the current relay request to finish"
            return
        }
        sessionDialog = when (state) {
            null -> null
            SessionState.Waiting -> {
                status.text = "Pairing: contacting the machine"
                secure(AlertDialog.Builder(this)
                    .setTitle("Pairing")
                    .setMessage("Contacting the machine through the relay.")
                    .setCancelable(false)
                    .setNegativeButton("Cancel pairing") { _, _ -> cancelSession(active) }
                    .create())
            }
            is SessionState.Confirm -> secure(AlertDialog.Builder(this)
                .setTitle("Pair with ${state.label}?")
                .setMessage(confirmText(state, System.nanoTime() / 1_000_000))
                .setCancelable(false)
                .setNegativeButton("Cancel") { _, _ -> active.decide(false) }
                .setPositiveButton("Import") { _, _ -> active.decide(true) }
                .create())
            is SessionState.ShowNumber -> secure(AlertDialog.Builder(this)
                .setTitle("Type this number on the machine")
                .setMessage("Type this number on the machine: ${state.number}\n\nThe phone then waits for the machine to finish.")
                .setCancelable(false)
                .setNegativeButton("Cancel pairing") { _, _ -> cancelSession(active) }
                .create())
            SessionState.AskNumber -> {
                val field = EditText(this).apply {
                    hint = "Number shown by the machine"
                    isSaveEnabled = false
                    inputType = InputType.TYPE_CLASS_NUMBER
                    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                }
                secure(AlertDialog.Builder(this)
                    .setTitle("Type the number the machine shows")
                    .setMessage("Type the 6-digit number within 3 minutes.")
                    .setView(field)
                    .setCancelable(false)
                    .setPositiveButton("Confirm") { _, _ -> active.typed(field.text.toString()) }
                    .setNegativeButton("Cancel pairing") { _, _ -> cancelSession(active) }
                    .create()).also { dialog ->
                    val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    confirm.isEnabled = false
                    field.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(text: android.text.Editable?) {
                            confirm.isEnabled = text != null && text.length == 6 && text.all { it in '0'..'9' }
                        }
                    })
                }
            }
            is SessionState.Paired -> secure(AlertDialog.Builder(this)
                .setTitle("Paired")
                .setMessage("Paired with ${state.label}.\nCheck value: ${state.check}\n\nApprove pair ${state.pair} on the relay. Select \"Approve on relay\" to copy the check value and open the relay approval page. Paste the value there when asked.")
                .setCancelable(false)
                .setPositiveButton("Approve on relay") { _, _ ->
                    finishSession("Paired with ${state.label}. " + if (approve(state.link, state.check)) COPIED else NO_BROWSER)
                }
                .setNegativeButton("Later") { _, _ -> finishSession("Paired with ${state.label}") }
                .create())
            is SessionState.Failed -> secure(AlertDialog.Builder(this)
                .setTitle("Pairing failed")
                .setMessage(state.message)
                .setCancelable(false)
                .setPositiveButton("OK") { _, _ -> finishSession("Pairing failed") }
                .create())
        }
        val dialog = sessionDialog
        if (state is SessionState.Confirm && dialog != null) tick(dialog, state)
    }

    private fun showRestartRequired() {
        ready = false
        showMachines()
        controls.forEach { it.isEnabled = false }
        messages.clear()
        inbox.removeAllViews()
        confirmation?.dismiss()
        confirmation = null
        pendingUri = null
        pendingBytes = null
        pendingCode = null
        status.text = "Private state unavailable. Force stop Straps Messages in Android settings, then reopen it."
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SCAN && data?.getBooleanExtra(ScanActivity.DENIED, false) == true) {
            status.text = "Camera permission denied. Allow the camera in Android settings, or type the code."
            return
        }
        if (requestCode == SCAN && data?.getBooleanExtra(ScanActivity.INTERRUPTED, false) == true) {
            status.text = "The camera permission request was interrupted. Select Scan again, or type the code."
            return
        }
        if (requestCode == SCAN && data?.getBooleanExtra(ScanActivity.UNAVAILABLE, false) == true) {
            status.text = "The camera is unavailable. Type the code instead."
            return
        }
        if (resultCode != RESULT_OK || restartRequired) return
        when (requestCode) {
            IMPORT -> {
                pendingUri = data?.data ?: return
                consumeImport()
            }
            SCAN -> {
                val text = data?.getStringExtra(ScanActivity.RESULT) ?: return
                try {
                    pendingCode = PairingProtocol.parseQr(text)
                    consumeCode()
                } catch (_: IllegalArgumentException) { status.text = "Not a Straps pairing code. Scan the code that straps-message-client pair prints, or type the code." }
            }
        }
    }

    private fun dropImportDuringSession(): Boolean {
        if (session == null || (pendingUri == null && pendingBytes == null)) return false
        pendingUri = null
        pendingBytes = null
        status.text = "Finish or cancel the pairing first, then select Import pairing document again"
        return true
    }

    private fun consumeImport() {
        if (busy || !ready || !foreground || isDestroyed || restartRequired || confirmation != null || dropImportDuringSession()) return
        pendingUri?.let { uri ->
            perform {
                pendingUri = null
                pendingBytes = contentResolver.openInputStream(uri)!!.use { PairingDocument.read(it) }
                "Review pairing identity"
            }
            return
        }
        val bytes = pendingBytes ?: return
        val preview = PairingDocument.preview(bytes)
        confirmation = secure(AlertDialog.Builder(this)
            .setTitle("Confirm trusted pairing")
            .setMessage("Relay: ${preview.origin}\nPair: ${preview.pair}\n\nVerify both through your trusted provisioning channel. The file contains secret keys.")
            .setNegativeButton("Cancel") { _, _ -> pendingBytes = null; confirmation = null }
            .setOnCancelListener { pendingBytes = null; confirmation = null }
            .setPositiveButton("Import") { _, _ ->
                confirmation = null
                if (dropImportDuringSession()) return@setPositiveButton
                pendingBytes = null
                perform {
                    val endpoint = client!!
                    endpoint.addPair(endpoint.importLabel(), bytes, null, true)
                    "Pairing imported"
                }
            }.create())
    }
}
