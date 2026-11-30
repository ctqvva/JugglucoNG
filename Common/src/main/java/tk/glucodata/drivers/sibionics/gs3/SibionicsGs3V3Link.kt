package tk.glucodata.drivers.sibionics.gs3

class SibionicsGs3V3Link(
    private val session: SibionicsGs3V3Session,
    private val transport: SibionicsGs3V3Transport,
    private val post: (Runnable) -> Unit,
    private val onEvent: (Event) -> Unit,
) {

    sealed class Event {
        data class Page(val page: SibionicsGs3V3Page.Page) : Event()
        object HistoryEnded : Event()
        data class HistoryRefused(val status: Int, val detail: Int) : Event()
        data class Failed(val reason: String) : Event()
        data class Note(val text: String) : Event()
    }

    private val lock = Any()
    private val pending = ArrayDeque<SibionicsGs3V3Session.Action.Send>()
    private var writeInFlight = false
    private var failed = false

    val state: SibionicsGs3V3Session.State get() = session.state

    fun start() = post { consume(session.start()) }

    fun onNotification(raw: ByteArray) = post { consume(session.onNotification(raw)) }

    fun onStepTimeout() = post { consume(session.onStepTimeout()) }

    fun onWriteResult(ok: Boolean) {
        synchronized(lock) {
            if (failed) return
            writeInFlight = false
        }
        if (!ok) {
            if (markFailed()) onEvent(Event.Failed("write failed"))
            return
        }
        drain()
    }

    private fun markFailed(): Boolean = synchronized(lock) {
        if (failed) false else {
            failed = true
            pending.clear()
            true
        }
    }

    private fun consume(actions: List<SibionicsGs3V3Session.Action>) {
        synchronized(lock) {
            for (action in actions) {
                if (failed) break
                when (action) {
                    is SibionicsGs3V3Session.Action.Send -> pending.addLast(action)
                    is SibionicsGs3V3Session.Action.Note -> onEvent(Event.Note(action.text))
                    is SibionicsGs3V3Session.Action.Page -> onEvent(Event.Page(action.page))
                    is SibionicsGs3V3Session.Action.HistoryEnded -> onEvent(Event.HistoryEnded)
                    is SibionicsGs3V3Session.Action.HistoryRefused ->
                        onEvent(Event.HistoryRefused(REFUSED_STATUS, action.detail))
                    is SibionicsGs3V3Session.Action.Failed ->
                        if (markFailed()) onEvent(Event.Failed(action.reason))
                }
            }
        }
        drain()
    }

    private fun drain() {
        val send = synchronized(lock) {
            if (failed || writeInFlight || pending.isEmpty()) return
            writeInFlight = true
            pending.removeFirst()
        }
        transport.write(send.wire) { ok -> onWriteResult(ok) }
    }

    private companion object {
        const val REFUSED_STATUS = 1
    }
}
