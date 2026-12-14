package straps.message.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.WindowInsets.Type
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import straps.message.AppSecrets
import straps.message.EndpointClient
import straps.message.EndpointStore
import straps.message.HttpSlots
import straps.message.InboxEntry
import straps.message.Message
import straps.message.PairEntry
import straps.message.PairingProtocol
import straps.message.PairingSession
import straps.message.RelayException
import straps.message.SessionState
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
        private var client: EndpointClient? = null
        @Volatile private var restartRequired = false
        private var pendingUri: Uri? = null
        private var pendingBytes: ByteArray? = null
        private var pendingCode: Pair<String, ByteArray>? = null
        @Volatile private var session: PairingSession? = null
        @Volatile private var sessionState: SessionState? = null
        @Volatile private var visible = java.lang.ref.WeakReference<MainActivity>(null)
    }
    private lateinit var status: TextView
    private lateinit var inbox: LinearLayout
    private lateinit var composer: EditText
    private lateinit var importButton: Button
    private lateinit var pairButton: Button
    private val controls = mutableListOf<Button>()
    private var replyTo: Pair<String, String>? = null
    private var busy = true
    private var ready = false
    @Volatile private var foreground = false
    private var confirmation: AlertDialog? = null
    private var sessionDialog: AlertDialog? = null
    private var shownState: SessionState? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            val padding = layout.paddingBottom
            layout.setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(Type.systemBars() or Type.displayCutout() or Type.ime())
                view.setPadding(padding + safe.left, padding + safe.top, padding + safe.right, padding + safe.bottom)
                insets
            }
        }
        status = TextView(this).apply { text = "Opening private state" }
        layout.addView(status)
        pairButton = button(layout, "Pair with machine") { choosePairing() }
        importButton = button(layout, "Import pairing document") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, IMPORT)
        }
        button(layout, "Refresh inbox") { perform { receiveAll() } }
        button(layout, "Retry saved submission") { perform { retryAll() } }
        val scroll = ScrollView(this)
        inbox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(inbox)
        layout.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        composer = EditText(this).apply {
            hint = "Reply text"
            minLines = 3
            isSaveEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        layout.addView(composer)
        button(layout, "Send reply") {
            val target = replyTo
            if (target == null) status.text = "Select an inbox message to reply" else {
                val text = composer.text.toString()
                perform { client!!.send(target.first, Message(text, target.second)); "Reply submitted" }
            }
        }
        setContentView(layout)
        controls.forEach { it.isEnabled = false }
        worker.execute {
            try {
                if (client == null) {
                    val storage = WrappedState(applicationContext)
                    client = EndpointClient(object : EndpointStore {
                        override fun load(): ByteArray? = storage.load()
                        override fun save(state: ByteArray) = storage.save(state)
                    })
                }
                update("Ready")
            } catch (failure: Exception) { update("State unavailable; no network enabled (${failure.javaClass.simpleName})") }
        }
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        visible = java.lang.ref.WeakReference(this)
        consumeImport()
        consumeCode()
        renderSession()
    }
    override fun onResume() {
        super.onResume()
        if (restartRequired) showRestartRequired()
    }
    override fun onStop() {
        foreground = false
        if (visible.get() === this) visible = java.lang.ref.WeakReference(null)
        confirmation?.dismiss()
        confirmation = null
        sessionDialog?.dismiss()
        sessionDialog = null
        shownState = null
        super.onStop()
    }

    private fun receiveAll(): String {
        val failures = client!!.receive().filter { it.error != null }.map { result ->
            val reason = (result.error as? RelayException)?.takeIf { it.status == 401 }?.let { "Not approved on relay yet" }
                ?: result.error!!.javaClass.simpleName
            "${result.label}: $reason"
        }
        return if (failures.isEmpty()) "Refresh finished" else "Refresh finished with errors\n" + failures.joinToString("\n")
    }

    private fun retryAll(): String {
        val failures = client!!.retry().filterValues { it != null }
        val labels = client!!.pairs().associate { it.pairing.pair to it.label }
        return if (failures.isEmpty()) "Retry finished" else "Retry failed; retry saved submission if needed\n" +
            failures.map { (pair, error) -> "${labels[pair] ?: pair}: ${error!!.javaClass.simpleName}" }.joinToString("\n")
    }

    private fun button(layout: LinearLayout, label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { if (!busy && !restartRequired && this@MainActivity.foreground) action() }
        controls.add(this)
        layout.addView(this)
    }

    private fun perform(action: () -> String) {
        if (busy || !ready || !foreground || restartRequired) return
        if (session != null) { status.text = "Finish or cancel the pairing first"; return }
        busy = true
        controls.forEach { it.isEnabled = false }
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

    private fun update(message: String) {
        val endpoint = client
        val snapshot: Pair<List<PairEntry>, List<InboxEntry>>? = if (restartRequired || endpoint == null) null else try {
            val pairs = endpoint.pairs()
            require(pairs.all { it.pairing.role == "app" })
            pairs to endpoint.inbox()
        } catch (_: Exception) {
            restartRequired = true
            null
        }
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (restartRequired) {
                showRestartRequired()
                return@runOnUiThread
            }
            ready = snapshot != null
            busy = false
            if (session == null) status.text = message
            val pairs = snapshot?.first.orEmpty()
            val confirmed = pairs.any { it.confirmed }
            controls.forEach { it.isEnabled = ready && confirmed }
            importButton.isEnabled = ready && pairs.size < straps.message.Labels.MAX_PAIRS
            pairButton.isEnabled = ready && session == null && pairs.size < straps.message.Labels.MAX_PAIRS
            consumeImport()
            consumeCode()
            inbox.removeAllViews()
            pairs.filter { it.confirmed }.forEach { pair -> pairHeader(pair) }
            snapshot?.second.orEmpty().forEach { entry ->
                val title = entry.message.from ?: "Untitled task"
                inbox.addView(TextView(this).apply { text = "Machine: ${entry.label}" })
                inbox.addView(TextView(this).apply { text = "From: $title\n${entry.message.text}"; setTextIsSelectable(true) })
                inbox.addView(Button(this).apply {
                    text = "Reply"
                    setOnClickListener {
                        if (!busy && !restartRequired) { replyTo = entry.pair to entry.mid; composer.hint = "Reply to $title"; composer.requestFocus() }
                    }
                })
            }
        }
    }

    private fun pairHeader(pair: PairEntry) {
        val routes = pair.routes
        val check = routes?.let { PairingProtocol.approvalCheck(it) }
        val checkLine = check?.let { "\nCheck value: $it" }.orEmpty()
        inbox.addView(TextView(this).apply { text = "${pair.label}\n${pair.pairing.origin}\nPair ${pair.pairing.pair}$checkLine"; setTextIsSelectable(true) })
        if (routes != null && check != null) inbox.addView(Button(this).apply {
            text = "Approve on relay"
            setOnClickListener { if (!busy && !restartRequired) approve(PairingProtocol.approvalLink(pair.pairing.origin, routes), check) }
        })
        inbox.addView(Button(this).apply {
            text = "Remove"
            setOnClickListener {
                if (busy || restartRequired || confirmation != null) return@setOnClickListener
                confirmation = secure(AlertDialog.Builder(this@MainActivity)
                    .setTitle("Remove ${pair.label}?")
                    .setMessage("This deletes the pair and its inbox from this phone. Its relay routes stay registered until the relay operator removes them.")
                    .setNegativeButton("Cancel") { _, _ -> confirmation = null }
                    .setOnCancelListener { confirmation = null }
                    .setPositiveButton("Remove") { _, _ ->
                        confirmation = null
                        perform { client!!.removePair(pair.pairing.pair); "Pair removed" }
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
        val known = runCatching { client?.pairs() }.getOrNull().orEmpty().map { it.pairing.origin }.distinct()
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
        controls.forEach { it.isEnabled = false }
        composer.isEnabled = false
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
