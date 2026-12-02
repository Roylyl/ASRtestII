package org.hotwordtest

fun main() {
    val callbacks = ArrayDeque<() -> Unit>()
    val session = RecordingSession { callbacks.addLast(it) }
    fun deliver() {
        while (callbacks.isNotEmpty()) callbacks.removeFirst().invoke()
    }
    val words = mutableListOf("样本" to 2f)
    val settings = RecordingSession.Settings(true, true, "campplus", "silero",
        .5, SpeakerDecisionConfig(), true, words, true, false)

    val first = checkNotNull(session.reserve(settings))
    check(session.reserve(settings) == null)
    words.clear()
    var stopped = 0
    session.requestStop(first)
    check(session.claim(first)?.terms == listOf("样本" to 2f))
    check(session.claim(first) == null)
    session.bind(first, { stopped++ }, {})
    check(stopped == 1 && session.current?.phase == RecordingSession.Phase.FINISHING)
    session.complete(first, false, emptyList(), null, null)
    deliver()

    val second = checkNotNull(session.reserve(settings))
    check(second != first && session.claim(second) == settings)
    var oldUpdates = 0
    val oldObserver: (RecordingSession.State?) -> Unit = { oldUpdates++ }
    session.observe(oldObserver)
    session.update(second) { it.copy(phase = RecordingSession.Phase.RECORDING, transcript = "正在记录") }
    session.removeObserver(oldObserver)
    var rebound: RecordingSession.State? = null
    session.observe { rebound = it }
    deliver()
    check(oldUpdates == 1 && rebound?.id == second && rebound?.transcript == "正在记录")
    check(rebound?.phase == RecordingSession.Phase.RECORDING)
    check(session.reserve(settings) == null)

    var requestedCaptureStop = 0
    var requestedSupplementStop = 0
    session.bind(second, { requestedCaptureStop++ }, { requestedSupplementStop++ })
    session.requestStop(first)
    check(requestedCaptureStop == 0)
    session.requestStop(second)
    check(requestedCaptureStop == 1)
    session.update(second) { it.copy(supplementRunning = true) }
    session.requestSupplementStop(second)
    check(requestedSupplementStop == 1)
    session.complete(second, false, emptyList(), null, null)
    session.update(second) { error("Completed recording cannot be overwritten") }
    deliver()
    check(rebound?.phase == RecordingSession.Phase.COMPLETED && rebound?.transcript == "正在记录")

    val third = checkNotNull(session.reserve(settings))
    session.fail(third, "无法启动")
    deliver()
    check(rebound?.phase == RecordingSession.Phase.FAILED && rebound?.status == "无法启动")
    check(session.claim(third) == null)
    println("RecordingSessionTest PASS")
}
