package org.hotwordtest

import org.json.JSONObject
import org.hotwordtest.ShortReplyReferenceReplay.ReferenceKey

fun main() {
    val source = "fixture.wav"
    fun member() = JSONObject().put("source", source).put("person", "anonymous:S1").put("kind", "short")
        .put("start_sample", 2000).put("end_sample", 26000)
        .put("family_start_sample", 1000).put("family_end_sample", 50000)
        .put("analysis_window_start", 0).put("analysis_window_end", 160000)
        .put("local_track", "0:1").put("family", "0:1:1000:50000").put("window_id", "1000:50000")
        .put("original_member_key", "Q1").put("evidence", "confirmed_group_original_short_member")

    fun rejection(row: JSONObject, complete: Boolean = true) =
        ShortReplyReferenceReplay.provenanceFailure(row, 160000, source, complete)

    check(rejection(member()) == null)
    check(rejection(member(), complete = false) == "reference_diagnostics_incomplete")
    check(rejection(member().put("source", "other.wav")) == "different_or_missing_source")
    check(rejection(member().apply { remove("family_start_sample") }) == "missing_original_family")
    check(rejection(member().put("family_start_sample", 3000)) == "inconsistent_original_ranges")
    check(rejection(member().put("evidence", "display_label")) == "not_original_short_member")
    check(rejection(member().put("window_id", "2000:26000")) == "not_original_short_member")
    check(rejection(member().apply { remove("original_member_key") }) == "not_original_short_member")

    val originals = listOf(ReferenceKey("anonymous:S1", 2000, 26000),
        ReferenceKey("anonymous:S1", 60000, 84000), ReferenceKey("anonymous:S1", 100000, 124000))
    val unchecked = ReferenceKey("anonymous:S1", 130000, 154000)
    val permitted = ShortReplyReferenceReplay.verifiedMembers(originals, bothModelsPassed = true)
    check(permitted == originals.toSet() && unchecked !in permitted)
    check(ShortReplyReferenceReplay.verifiedMembers(originals.take(2), bothModelsPassed = true).isEmpty())
    check(ShortReplyReferenceReplay.verifiedMembers(originals, bothModelsPassed = false).isEmpty())
    println("PASS short reply reference provenance and verified-member admission")
}
