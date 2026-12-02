package org.hotwordtest

import android.os.Handler
import android.os.Looper
import java.util.UUID

/** In-process handoff from the visible start action to the foreground service. */
internal class RecordingSession(private val dispatch: (() -> Unit) -> Unit) {
    enum class Phase { PREPARING, RECORDING, FINISHING, COMPLETED, FAILED }

    data class Settings(
        val useVad: Boolean,
        val speakerEnabled: Boolean,
        val speakerKey: String,
        val vadKey: String,
        val threshold: Double,
        val decisionConfig: SpeakerDecisionConfig,
        val turnMode: Boolean,
        val terms: List<Pair<String, Float>>,
        val recoveryRequested: Boolean,
        val learn: Boolean
    )

    data class State(
        val id: String,
        val phase: Phase = Phase.PREPARING,
        val status: String = "正在准备录音…",
        val transcript: String = "",
        val preview: String = "",
        val supplementRunning: Boolean = false,
        val reviewRows: List<TranscriptReview.Row> = emptyList(),
        val continuousText: ContinuousFileText? = null,
        val learning: VoiceLearningRun? = null
    ) {
        val running get() = phase == Phase.PREPARING || phase == Phase.RECORDING || phase == Phase.FINISHING
    }

    private val listeners = mutableSetOf<(State?) -> Unit>()
    private var pending: Settings? = null
    private var stopCapture: (() -> Unit)? = null
    private var stopSupplement: (() -> Unit)? = null
    private var dispatchQueued = false
    @Volatile var current: State? = null
        private set

    @Synchronized fun reserve(settings: Settings): String? {
        if (current?.running == true) return null
        val source = "live:" + UUID.randomUUID()
        pending = settings.copy(terms = settings.terms.toList())
        setState(State(source))
        return source
    }

    @Synchronized fun claim(id: String): Settings? {
        if (current?.let { it.id == id && it.running } != true) return null
        return pending.also { pending = null }
    }

    @Synchronized fun bind(id: String, stop: () -> Unit, stopRecovery: () -> Unit) {
        val state = current?.takeIf { it.id == id && it.running } ?: return
        stopCapture = stop
        stopSupplement = stopRecovery
        if (state.phase == Phase.FINISHING) stop()
    }

    @Synchronized fun requestStop(id: String) {
        val state = current?.takeIf { it.id == id && it.running } ?: return
        stopCapture?.invoke()
        if (state.supplementRunning) stopSupplement?.invoke()
        if (state.phase != Phase.FINISHING) {
            setState(state.copy(phase = Phase.FINISHING, status = "正在结束并刷新尾句…", preview = ""))
        }
    }

    @Synchronized fun requestSupplementStop(id: String) {
        if (current?.let { it.id == id && it.supplementRunning } == true) stopSupplement?.invoke()
    }

    @Synchronized fun update(id: String, change: (State) -> State) {
        current?.takeIf { it.id == id && it.running }?.let { setState(change(it)) }
    }

    @Synchronized fun complete(id: String, failed: Boolean, rows: List<TranscriptReview.Row>,
                               continuous: ContinuousFileText?, learning: VoiceLearningRun?) {
        val state = current?.takeIf { it.id == id && it.running } ?: return
        clearCommands()
        setState(state.copy(phase = if (failed) Phase.FAILED else Phase.COMPLETED,
            preview = "", supplementRunning = false, reviewRows = rows.toList(),
            continuousText = continuous, learning = learning))
    }

    @Synchronized fun fail(id: String, status: String) {
        val state = current?.takeIf { it.id == id && it.running } ?: return
        clearCommands()
        setState(state.copy(phase = Phase.FAILED, status = status, preview = "", supplementRunning = false))
    }

    fun observe(listener: (State?) -> Unit) {
        synchronized(this) { listeners.add(listener) }
        listener(current)
    }

    @Synchronized fun removeObserver(listener: (State?) -> Unit) {
        listeners.remove(listener)
    }

    private fun clearCommands() {
        pending = null
        stopCapture = null
        stopSupplement = null
    }

    private fun setState(state: State) {
        if (current == state) return
        current = state
        if (dispatchQueued) return
        dispatchQueued = true
        dispatch {
            val (snapshot, targets) = synchronized(this) {
                dispatchQueued = false
                current to listeners.toList()
            }
            for (listener in targets) listener(snapshot)
        }
    }

    companion object {
        val shared by lazy {
            val handler = Handler(Looper.getMainLooper())
            RecordingSession { callback -> handler.post(callback) }
        }
    }
}
