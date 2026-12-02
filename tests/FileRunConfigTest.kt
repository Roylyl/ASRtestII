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

    val rawId = WavReader.RAW_AUDIO_ID_PREFIX + "0".repeat(64)
    val audio = WavReader.Decoded(FloatArray(1600), 48000, 2, 4800, true, rawId)
    val location = FileSourceIdentity.zipEntry("content://fixtures.wav.zip", 2, "帧.wav")
    val source = FileSourceIdentity.recording(location, audio.samples, rawId)
    val provenance = JSONObject()
    FileRunTrace(probe).apply {
        decodedInput(audio, location, source)
        finish(provenance, FileSourceIdentity.diagnosticId(source), reused = false)
    }
    check(provenance.getString("raw_audio_id") == rawId && provenance.getString("source_location") == location)
    check(provenance.getString("pcm_view_id") == provenance.getString("audio_id") + ":antialias-fir-v1")
    val mapping = provenance.getJSONObject("source_time_mapping")
    check(mapping.getInt("source_frames") == 4800 && mapping.getInt("pcm_samples") == 1600)
    check(mapping.getInt("source_frame_rate") == 48000 && mapping.getInt("pcm_sample_rate") == 16000)
    println("PASS file run configuration and actual-path diagnostics")
}
