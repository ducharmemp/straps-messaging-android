package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import straps.message.android.ConversationKey
import straps.message.android.Conversations
import straps.message.android.InboxRefresh
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

class InboxRefreshTest {
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private val store = PairingTest.MemoryStore()
    private val relay = PairingTest().Mailboxes()
    private val pair = Pairing("app", "https://relay.example", "1".repeat(32), Credentials("2".repeat(32), "3".repeat(64), "4".repeat(64)),
        Credentials("5".repeat(32), "6".repeat(64), "7".repeat(64)))
    private val thread = "8".repeat(32)
    private val request = "9".repeat(32)
    private val key = Conversations.sessionKey(pair.pair, thread)
    private val alerts = mutableListOf<Pair<ConversationKey, String>>()
    private fun open() = EndpointClient(store, relay::connect)
    private fun drain(client: EndpointClient, active: () -> Boolean = { true }) = InboxRefresh.drain(client, active) { k, title -> alerts.add(k to title) }
    private fun id(n: Int) = "%032x".format(n)

    init {
        open().use { it.addPair("Private label", StrictJson.bytes(pair.json()), null, true) }
    }

    private fun queue(n: Int, text: String, target: String = thread) {
        val context = Context(pair.pair, pair.receive.route, id(n), "editor-to-app")
        val envelope = Codec.encode(Codec.key(pair.receive.key), context, Message(text, from = "Private task", threadId = target))
        relay.queued.getOrPut(pair.receive.route) { ArrayDeque() }.addLast(id(n) to envelope)
    }

    private fun event(n: Int, data: String, event: Int = n, part: Int = 1, total: Int = 1, target: String = thread) {
        val body = StrictJson.objectNode().put("id", id(event)).put("part", part).put("total", total).put("data", data)
        queue(n, "STRAPS/1 " + StrictJson.line(body), target)
    }

    @Test fun multipart() {
        event(1, """{"kind":"permission","text":"Private action",""", total = 2)
        open().use { drain(it) }
        checked("refreshIncomplete", alerts.isEmpty())
        event(2, """"request":"$request","choices":["Allow"]}""", event = 1, part = 2, total = 2)
        queue(3, "Private message")
        open().use { drain(it) }
        checked("refreshMultipart", alerts == listOf(key to "Permission request"))
        alerts.clear()
        event(4, """{"kind":"question","text":"Private question","request":"${id(5)}","free":true}""")
        open().use { drain(it) }
        checked("refreshQuestion", alerts == listOf(key to "Question"))
    }

    @Test fun closedAndAnswered() {
        val prompt = """{"kind":"permission","text":"Private action","request":"$request","choices":["Allow"]}"""
        event(1, prompt)
        event(2, """{"kind":"closed","text":"Done","request":"$request"}""")
        open().use { drain(it) }
        checked("refreshClosed", alerts == listOf(key to "New message"))
        alerts.clear()
        val answered = id(6)
        open().use {
            it.send(pair.pair, Message("""STRAPS-ANSWER/1 {"index":1}""", answered, threadId = thread))
            event(3, prompt.replace(request, answered))
            drain(it)
        }
        checked("refreshAnswered", alerts == listOf(key to "New message"))
    }

    @Test fun subagentAcrossDrains() {
        event(1, """{"kind":"subagent","text":"Private parent","parent":"${id(20)}","status":"working"}""")
        open().use { drain(it) }
        checked("refreshChildMetadata", alerts.isEmpty())
        queue(2, "Private progress")
        event(3, """{"kind":"assistant","text":"Private result"}""")
        open().use { drain(it) }
        checked("refreshChildQuiet", alerts.isEmpty())
        event(4, """{"kind":"permission","text":"Private action","request":"$request","choices":["Allow"]}""")
        open().use {
            drain(it)
            checked("refreshChildPermission", alerts == listOf(key to "Subagent permission request"))
            checked("refreshChildKeep", InboxRefresh.keepAlert(Conversations.group(it.history(), emptyList()).getValue(key)))
        }
        alerts.clear()
        queue(5, "More progress")
        open().use { drain(it) }
        checked("refreshChildNoRepeat", alerts.isEmpty())
        event(6, """{"kind":"closed","text":"Done","request":"$request"}""")
        open().use {
            drain(it)
            val chat = Conversations.group(it.history(), emptyList()).getValue(key)
            checked("refreshChildClose", alerts.isEmpty() && chat.rows.any { row -> row.mid == id(5) && row.unread } && !InboxRefresh.keepAlert(chat))
        }
    }

    @Test fun grandchildPrompt() {
        val child = id(20)
        val grandchild = id(21)
        event(1, """{"kind":"subagent","text":"Private root","parent":"$thread","status":"working"}""", target = child)
        event(2, """{"kind":"subagent","text":"Private child","parent":"$child","status":"idle"}""", target = grandchild)
        event(3, """{"kind":"question","text":"Private question","request":"$request","free":true}""", target = grandchild)
        open().use {
            drain(it)
            val chats = Conversations.group(it.history(), emptyList())
            val middle = chats.getValue(Conversations.sessionKey(pair.pair, child))
            checked("refreshIntermediate", middle.rows.isEmpty() && middle.subagent?.parent == thread)
            checked("refreshGrandchild", alerts == listOf(Conversations.sessionKey(pair.pair, grandchild) to "Subagent question"))
        }
    }
    @Test fun rejectEditorBeforeNetwork() {
        val state = StrictJson.parse(store.snapshot!!)
        (state["pairs"][0]["pairing"] as ObjectNode).put("role", "editor")
        store.snapshot = StrictJson.bytes(state)
        var connections = 0
        val failure = runCatching { EndpointClient(store) { connections++; relay.connect(it) }.use { drain(it) } }.exceptionOrNull()
        checked("refreshRole", failure is IllegalArgumentException && connections == 0 && alerts.isEmpty())
    }

    @Test fun failedAckAndRedelivery() {
        queue(1, "Private message")
        relay.beforeResponse = { if (it == "DELETE") throw IOException("ack failed") }
        val failed = open().use { drain(it) }
        checked("refreshAck", failed.single().error is IOException && alerts == listOf(key to "New message"))
        alerts.clear()
        relay.beforeResponse = {}
        val retried = open().use { drain(it) }
        checked("refreshRedelivery", retried.first().entry?.mid == id(1) && alerts.isEmpty())
    }

    @Test fun cancelDuringGet() {
        queue(1, "First")
        queue(2, "Second")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = AtomicBoolean(true)
        val methods = mutableListOf<String>()
        relay.beforeResponse = { method ->
            methods.add(method)
            if (method == "GET") {
                started.countDown()
                check(release.await(10, SECONDS))
            }
        }
        val task = FutureTask { open().use { drain(it, active::get) } }
        Thread(task).start()
        try {
            check(started.await(10, SECONDS))
            active.set(false)
        } finally { release.countDown() }
        val results = task.get(10, SECONDS)
        checked("refreshCancel", methods == listOf("GET", "DELETE") && results.single().entry?.mid == id(1) && alerts == listOf(key to "New message"))
    }
}
