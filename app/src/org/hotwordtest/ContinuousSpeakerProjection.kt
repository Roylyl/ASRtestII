package org.hotwordtest

import org.json.JSONArray
import org.json.JSONObject

/** Reviews consume acoustic intervals. Only the final projection consumes token bounds. */
internal object ContinuousSpeakerProjection {
    private const val boundaryGuard = 2400 // 150 ms at 16 kHz
    private val acousticReviewMethods = setOf(
        "independent_short_file_references",
        "shifted_activity_independent_anchors",
        "confirmed_same_speaker_continuation",
        "supplemental_independent_short_file_references",
        "same_speaker_across_activity_windows",
        "additional_independent_file_windows"
    )

    /** Give existing reviewers their nonempty-text signal only on original acoustic ranges. */
    fun reviewRows(acousticRows: JSONArray, pieces: Sequence<FileTokenTimeline.Piece>): JSONArray {
        val rows = JSONArray(acousticRows.toString())
        var index = 0
        for (piece in pieces) {
            if (!piece.timingUsable || piece.text.isBlank()) continue
            while (index < rows.length() && rows.getJSONObject(index).getInt("end_sample") <= piece.start) index++
            val row = rows.optJSONObject(index) ?: break
            if (piece.start >= row.getInt("start_sample") && piece.end <= row.getInt("end_sample") && !row.has("text")) {
                // Readiness for review only. The displayed text always comes from the ASR pieces.
                row.put("text", piece.text)
            }
        }
        return rows
    }

    /** The review may subdivide a range but cannot relocate or discard acoustic evidence. */
    fun preservesAcousticRanges(original: JSONArray, reviewed: JSONArray): Boolean {
        var index = 0
        for (i in 0 until original.length()) {
            val range = original.getJSONObject(i)
            var position = range.getInt("start_sample")
            val end = range.getInt("end_sample")
            while (position < end) {
                val row = reviewed.optJSONObject(index++) ?: return false
                if (row.optInt("start_sample", -1) != position) return false
                val next = row.optInt("end_sample", -1)
                if (next <= position || next > end) return false
                position = next
            }
        }
        return index == reviewed.length()
    }

    private fun accepted(provenance: JSONObject?): Boolean {
        val method = provenance?.optString("method") ?: return false
        return when (method) {
            "pure_activity_voice_evidence" -> true
            "global_dual_model_anonymous_display_review" -> accepted(provenance.optJSONObject("original_provenance"))
            else -> method in acousticReviewMethods
        }
    }

    private data class Attribution(val display: String, val id: String? = null)
    private data class Group(
        val start: Int,
        var end: Int,
        val text: StringBuilder,
        val person: Attribution,
        val methods: MutableSet<String>,
        val projectionReasons: JSONObject = JSONObject()
    )

    class Projector(private val evidence: JSONArray) {
        private var index = 0
        private val reasons = JSONObject()

        fun diagnostics() = JSONObject(reasons.toString())

        private fun count(target: JSONObject, reason: String) {
            target.put(reason, target.optInt(reason) + 1)
        }

        /** Inspect opposing evidence for diagnostics without altering the first-interval decision. */
        private fun blockedReason(piece: FileTokenTimeline.Piece): String {
            var hasActivity = false
            var unsupported = false
            var id: String? = null
            for (i in index until evidence.length()) {
                val row = evidence.getJSONObject(i)
                if (row.getInt("start_sample") >= piece.end) break
                if (row.getInt("end_sample") <= piece.start) continue
                hasActivity = true
                if (row.optString("speaker_display") == overlap.display) return "overlap_evidence"
                val provenance = row.optJSONObject("speaker_identity_provenance")
                if (row.optString("association_status") == "conflicting_speaker_evidence" ||
                    provenance?.optString("method") == "conflicting_voice_evidence") return "competing_speakers"
                val candidate = (row.opt("stable_speaker_id") as? String)?.takeIf { it.isNotBlank() } ?: continue
                if (!accepted(provenance)) {
                    unsupported = true
                } else {
                    if (id != null && candidate != id) return "competing_speakers"
                    id = candidate
                }
            }
            return when {
                id != null -> "projector_guard"
                unsupported -> "unsupported_acoustic_provenance"
                hasActivity -> "no_confirmed_acoustic_label"
                else -> "no_acoustic_activity"
            }
        }

        /** Called in source order. Each region keeps its original X-ASR text exactly. */
        fun append(pieces: List<FileTokenTimeline.Piece>, rows: JSONArray) {
            val groups = mutableListOf<Group>()
            for (piece in pieces) {
                while (index < evidence.length() && evidence.getJSONObject(index).getInt("end_sample") <= piece.start) index++
                val candidate = evidence.optJSONObject(index)
                val provenance = candidate?.optJSONObject("speaker_identity_provenance")
                val person = when {
                    !piece.timingUsable || candidate == null || candidate.getInt("start_sample") >= piece.end -> unknown
                    candidate.optString("speaker_display") == overlap.display -> overlap
                    candidate.getInt("start_sample") > piece.start - boundaryGuard ||
                        candidate.getInt("end_sample") < piece.end + boundaryGuard -> unknown
                    !accepted(provenance) -> unknown
                    else -> (candidate.opt("stable_speaker_id") as? String)?.takeIf { it.isNotBlank() }
                        ?.let { Attribution(candidate.getString("speaker_display"), it) } ?: unknown
                }
                val method = provenance?.optString("method").orEmpty().takeIf { person.id != null && it.isNotBlank() }
                val reason = when {
                    !piece.timingUsable -> "timing_unavailable"
                    person.id != null -> "projected_visible"
                    person == overlap -> "overlap_evidence"
                    else -> blockedReason(piece)
                }
                count(reasons, reason)
                val previous = groups.lastOrNull()
                if (previous != null && previous.person == person && previous.end == piece.start) {
                    previous.end = piece.end
                    previous.text.append(piece.text)
                    if (method != null) previous.methods.add(method)
                    count(previous.projectionReasons, reason)
                } else {
                    groups += Group(piece.start, piece.end, StringBuilder(piece.text), person,
                        if (method == null) mutableSetOf() else mutableSetOf(method)).also { count(it.projectionReasons, reason) }
                }
            }
            for (group in groups) {
                val provenance = JSONObject().put("method", "display_only_token_projection").put("learning_allowed", false)
                    .put("projection_reasons", group.projectionReasons)
                if (group.methods.isNotEmpty()) provenance.put("acoustic_review_methods", JSONArray(group.methods.toList()))
                rows.put(JSONObject().put("start_sample", group.start).put("end_sample", group.end)
                    .put("start_ms", group.start / 16L).put("end_ms", group.end / 16L)
                    .put("text", group.text.toString()).put("speaker_id", JSONObject.NULL).put("speaker_candidates", JSONArray())
                    .put("speaker_display", group.person.display).put("stable_speaker_id", group.person.id ?: JSONObject.NULL)
                    .put("recognition_status", "completed").put("association_status", "predicted_token_projection")
                    .put("speaker_identity_provenance", provenance)
                    .put("time_source", "16kHz原音坐标，词元位置是预测时间"))
            }
        }
    }

    private val unknown = Attribution("说话人未识别")
    private val overlap = Attribution("多人重叠")
}
