package org.hotwordtest

import org.hotwordtest.ReferenceOwnershipShadow.Admission
import org.json.JSONObject

private fun support(start: Long, length: Long, source: String = "recording.wav", view: String = "view:$start") =
    SpeakerEvidenceGroups.Support(source, start, start + length, view)

private fun snapshotContains(snapshot: org.json.JSONArray, owner: String, claim: SpeakerEvidenceGroups.Support): Boolean {
    fun carries(row: JSONObject) = row.getString("source") == claim.source &&
        row.getLong("start_sample") == claim.start && row.getLong("end_sample") == claim.end
    for (index in 0 until snapshot.length()) {
        val row = snapshot.getJSONObject(index)
        if (row.optString("id") == owner) {
            val supports = row.getJSONArray("supports")
            if ((0 until supports.length()).any { carries(supports.getJSONObject(it)) }) return true
        }
        val shortGroups = row.optJSONArray("short_groups") ?: continue
        for (slot in 0 until shortGroups.length()) {
            val shortGroup = shortGroups.getJSONObject(slot)
            if (shortGroup.getString("id") != owner) continue
            val members = shortGroup.getJSONArray("members")
            if ((0 until members.length()).any { carries(members.getJSONObject(it).getJSONObject("support")) }) return true
        }
    }
    return false
}

private fun reproduceProductionConflict(longFirst: Boolean) {
    val registry = SpeakerEvidenceGroups(2, SpeakerDecisionConfig())
    val established = floatArrayOf(1f, 0f)
    val newVoice = floatArrayOf(0f, 1f)
    registry.observe(established, support(0, 48000))
    check(registry.observe(established, support(64000, 48000)).getString("speaker_id") == "S1")
    val longClip = support(200000, 48000)
    val shortClip = support(200000, 24000)
    val shadow = ReferenceOwnershipShadow()

    fun firstLong(): String {
        val result = registry.observe(newVoice, longClip)
        check(result.getBoolean("support_consumed"))
        return result.getString("pending_key")
    }

    if (longFirst) {
        check(shadow.reserve(firstLong(), longClip) == Admission.INDEPENDENT)
    }
    val firstShort = registry.observeShort(newVoice, shortClip)
    check(firstShort.getBoolean("support_consumed"))
    val shortKey = firstShort.getString("pending_key")
    if (longFirst) {
        check(shadow.reserve(shortKey, shortClip) == Admission.OTHER_OWNER_CONFLICT)
    } else {
        check(shadow.reserve(shortKey, shortClip) == Admission.INDEPENDENT)
    }
    registry.observeShort(newVoice, support(320000, 24000))
    val shortId = registry.observeShort(newVoice, support(400000, 24000)).getString("speaker_id")
    if (!longFirst) {
        shadow.promote(shortKey, shortId)
        check(shadow.reserve(firstLong(), longClip) == Admission.OTHER_OWNER_CONFLICT)
    }
    val longId = registry.observe(newVoice, support(500000, 48000)).getString("speaker_id")
    check(shortId != longId)
    val committed = registry.snapshot()
    check(snapshotContains(committed, shortId, shortClip))
    check(snapshotContains(committed, longId, longClip))
    val restored = SpeakerEvidenceGroups(2, SpeakerDecisionConfig()).apply { restore(committed) }.snapshot()
    check(snapshotContains(restored, shortId, shortClip) && snapshotContains(restored, longId, longClip))
}

fun main() {
    reproduceProductionConflict(longFirst = true)
    reproduceProductionConflict(longFirst = false)
    val shadow = ReferenceOwnershipShadow()
    val original = support(100, 100)
    check(shadow.reserve("P1", original) == Admission.INDEPENDENT)
    val beforeTemporary = shadow.snapshot()
    check(shadow.reserve("Q1", support(200, 200)) == Admission.INDEPENDENT)
    check(shadow.reserve("Q2", support(250, 50)) == Admission.OTHER_OWNER_CONFLICT)
    shadow.cancel("Q1")
    check(shadow.reserve("Q2", support(250, 50)) == Admission.INDEPENDENT)
    shadow.restore(beforeTemporary)
    check(shadow.snapshot() == beforeTemporary)
    shadow.promote("P1", "S1")
    check(shadow.reserve("P1", support(110, 40, view = "shifted")) == Admission.SAME_OWNER_REUSE)
    check(shadow.reserve("S1", support(110, 40, view = "different crop")) == Admission.SAME_OWNER_REUSE)
    shadow.cancel("P1")
    check(shadow.reserve("Q3", original) == Admission.OTHER_OWNER_CONFLICT)
    check(shadow.reserve("Q4", support(100, 100, source = "other-recording.wav")) == Admission.INDEPENDENT)
    val fingerprint = "0123456789abcdef".repeat(4)
    val other = "abcdef0123456789".repeat(4)
    fun namedSource(digest: String, location: String) = "pcm-f32le-16000-v1:$digest:$location"
    check(shadow.reserve("P5", support(100, 100, namedSource(fingerprint, "a.wav"))) == Admission.INDEPENDENT)
    check(shadow.reserve("P6", support(100, 100, namedSource(fingerprint, "b.wav"))) == Admission.OTHER_OWNER_CONFLICT)
    check(shadow.reserve("P7", support(100, 100, namedSource(other, "a.wav"))) == Admission.INDEPENDENT)
    println("PASS legacy dual consumption reproduced in both orders; shadow blocks duplicate ownership and preserves half-open, alias, rollback and recording identity rules")
}
