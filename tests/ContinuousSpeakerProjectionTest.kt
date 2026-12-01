package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject

fun main() {
    fun row(start: Int, end: Int) = JSONObject().put("start_sample", start).put("end_sample", end)
    val acoustic = JSONArray().put(row(0, 12000)).put(row(12000, 20000)).put(row(20000, 30000))
    val pieces = listOf(
        FileTokenTimeline.Piece(500, 3000, "句首", true),
        FileTokenTimeline.Piece(5000, 7000, "保持正文", true),
        FileTokenTimeline.Piece(11500, 13000, "跨界", true),
        FileTokenTimeline.Piece(14500, 17000, "重叠", true),
        FileTokenTimeline.Piece(22500, 26600, "时间待定", false)
    )
    val eligible = ContinuousSpeakerProjection.reviewRows(acoustic, pieces.asSequence())
    check(!acoustic.getJSONObject(0).has("text"))
    check(eligible.getJSONObject(0).getString("text") == "句首")
    check(eligible.getJSONObject(1).getString("text") == "重叠")
    check(!eligible.getJSONObject(2).has("text"))
    check(!ContinuousSpeakerProjection.reviewRows(acoustic, sequenceOf(pieces[2])).getJSONObject(1).has("text"))

    val reviewed = JSONArray()
        .put(row(0, 12000).put("speaker_display", "说话人1").put("stable_speaker_id", "anonymous:S1")
            .put("text", "复核用临时文字").put("speaker_identity_provenance",
                JSONObject().put("method", "independent_short_file_references")))
        .put(row(12000, 20000).put("speaker_display", "多人重叠"))
        .put(row(20000, 30000).put("speaker_display", "说话人2").put("stable_speaker_id", "anonymous:S2")
            .put("speaker_identity_provenance", JSONObject().put("method", "pure_activity_voice_evidence")))
    check(ContinuousSpeakerProjection.preservesAcousticRanges(acoustic, reviewed))
    check(ContinuousSpeakerProjection.preservesAcousticRanges(acoustic,
        JSONArray().put(row(0, 3000)).put(row(3000, 12000)).put(row(12000, 20000)).put(row(20000, 30000))))
    check(!ContinuousSpeakerProjection.preservesAcousticRanges(acoustic,
        JSONArray().put(row(0, 2999)).put(row(3000, 12000)).put(row(12000, 20000)).put(row(20000, 30000))))
    check(!ContinuousSpeakerProjection.preservesAcousticRanges(acoustic,
        JSONArray().put(row(0, 12001)).put(row(12001, 20000)).put(row(20000, 30000))))

    val output = JSONArray()
    val projector = ContinuousSpeakerProjection.Projector(reviewed)
    projector.append(pieces, output)
    val rows = List(output.length()) { output.getJSONObject(it) }
    check(rows.joinToString("") { it.getString("text") } == pieces.joinToString("") { it.text })
    check(rows[0].isNull("stable_speaker_id"))
    check(rows[1].getString("stable_speaker_id") == "anonymous:S1")
    check(rows[1].getJSONObject("speaker_identity_provenance")
        .getJSONArray("acoustic_review_methods").getString(0) == "independent_short_file_references")
    check(rows[2].isNull("stable_speaker_id"))
    check(rows[3].getString("speaker_display") == "多人重叠")
    check(rows[4].isNull("stable_speaker_id"))
    check(rows.all { !it.getJSONObject("speaker_identity_provenance").getBoolean("learning_allowed") })
    val counts = projector.diagnostics()
    check(counts.getInt("projected_visible") == 1)
    check(counts.getInt("projector_guard") == 1)
    check(counts.getInt("overlap_evidence") == 2)
    check(counts.getInt("timing_unavailable") == 1)

    fun confirmed(start: Int, end: Int, id: String, method: String = "pure_activity_voice_evidence") =
        row(start, end).put("stable_speaker_id", id).put("speaker_display", id)
            .put("speaker_identity_provenance", JSONObject().put("method", method))
    val shortEvidence = JSONArray().put(row(0, 1600))
        .put(confirmed(1600, 6400, "anonymous:S1", "shifted_activity_independent_anchors"))
        .put(row(6400, 8000))
    val shortAnswer = JSONArray()
    ContinuousSpeakerProjection.Projector(shortEvidence).append(
        listOf(FileTokenTimeline.Piece(3999, 4001, "嗯", true)), shortAnswer
    )
    val shortRow = shortAnswer.getJSONObject(0)
    check(shortRow.getString("text") == "嗯" && shortRow.isNull("stable_speaker_id"))
    val shortReason = shortRow.getJSONObject("speaker_identity_provenance").getJSONObject("projection_reasons")
    check(shortReason.getInt("projector_guard") == 1)

    val speakers = JSONArray().put(confirmed(0, 12000, "anonymous:S1"))
        .put(confirmed(12000, 20000, "anonymous:S2"))
        .put(row(20000, 26000).put("speaker_display", "多人重叠"))
    val boundaryOutput = JSONArray()
    val boundaries = ContinuousSpeakerProjection.Projector(speakers)
    boundaries.append(listOf(FileTokenTimeline.Piece(11500, 12500, "换人", true),
        FileTokenTimeline.Piece(19600, 20500, "重叠边缘", true)), boundaryOutput)
    check(boundaryOutput.getJSONObject(0).isNull("stable_speaker_id"))
    check(boundaryOutput.getJSONObject(1).isNull("stable_speaker_id"))
    check(boundaries.diagnostics().getInt("competing_speakers") == 1)
    check(boundaries.diagnostics().getInt("overlap_evidence") == 1)
    println("PASS text, guarded labels, half-second core, crossing speakers, overlap and projection diagnostics")
}
