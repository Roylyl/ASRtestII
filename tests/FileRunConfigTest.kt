package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject

fun main() {
    val requested = FileRunConfig.Features(
        vad = true, speaker = true, speakerTurns = true, continuousTokens = false, wavAntialias = false,
        reviewLong = true, reviewShifted = true, reviewSeams = true, reviewGlobal = true, learning = true
    )
    val production = FileRunConfig(requested, "silero", "cam", 0.5, SpeakerDecisionConfig(),
        emptyList(), readOnly = false, reviewEnabled = true, resume = false)
    val probe = production.copy(readOnly = true)
    check(production.collectLearning && !probe.collectLearning)
    check(probe.reviewLong && probe.reviewShifted && probe.reviewSeams && probe.reviewGlobal)
    check(probe.skipReasons().getString("voice_learning") == "read_only")
    val manualCandidates = production.copy(requested = requested.copy(learning = false))
    check(manualCandidates.collectLearning && manualCandidates.learningSkipReason == "disabled_in_settings")
    check(!production.copy(requested = requested.copy(continuousTokens = true)).collectLearning)
    check(!production.copy(requested = requested.copy(wavAntialias = true)).collectLearning)
    val noVad = probe.copy(requested = requested.copy(vad = false, continuousTokens = true))
    check(!noVad.useSpeaker && !noVad.useTurns && !noVad.continuousTokens && !noVad.reviewLong)
    check(noVad.skipReasons().getString("review_long_activity") == "speaker_turns_disabled")

    fun range(start: Int, end: Int) = JSONObject().put("start_sample", start).put("end_sample", end)
    val record = JSONObject().put("status", "completed").put("file_asr_alignment", "legacy_fallback")
        .put("asr_segments", JSONArray().put(range(0, 300)).put(range(100, 250)).put(range(500, 600)))
        .put("speaker_turn_transcripts", JSONArray().put(range(0, 300).put("text", "你好")))
    FileRunTrace(probe).finish(record, "source", reused = false)
    check(record.getJSONObject("activity_stats").getLong("vad_coverage_samples") == 400L)
    check(record.getJSONObject("activity_stats").getInt("pending_text_rows") == 1)
    check(!record.getJSONObject("applied_features").has("continuous_tokens"))
    check(record.getJSONObject("fallback_reasons").getString("continuous_tokens") == "projection_unavailable")
    println("PASS file run configuration and actual-path diagnostics")
}
