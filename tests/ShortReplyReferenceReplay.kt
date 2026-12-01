package org.hotwordtest

import android.content.res.AssetManager
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Read-only diagnostic over frozen natural speech cores and original, independent supports. */
internal object ShortReplyReferenceReplay {
    private const val MIN_QUERY = 7200
    private const val MAX_QUERY = 48000
    private const val SHORT_ANCHOR_LENGTH = 24000
    private const val FAMILY_BUDGET = 2
    private const val MIN_CENTER = 0.60
    private val models = listOf(SpeakerModels.CAM, SpeakerModels.ERES)

    private data class Span(val start: Int, val end: Int) {
        val length get() = end - start
        fun overlaps(other: Span) = start < other.end && other.start < end
        fun contains(other: Span) = start <= other.start && end >= other.end
        fun centerCrop(length: Int): Span {
            val begin = start + (this.length - length) / 2
            return Span(begin, begin + length)
        }
        fun json() = JSONObject().put("start_sample", start).put("end_sample", end)
    }

    private data class Reference(val person: String, val span: Span, val family: String, val familySpan: Span, val kind: String) {
        fun key() = ReferenceKey(person, span.start, span.end)
    }
    internal data class ReferenceKey(val person: String, val start: Int, val end: Int) {
        fun json() = JSONObject().put("person", person).put("start_sample", start).put("end_sample", end)
    }
    private data class Vote(val score: Double, val vector: FloatArray)
    private data class Score(val person: String, val strongest: Double, val independent: Double, val center: Double)

    private fun objects(json: JSONArray?) = List(json?.length() ?: 0) { json!!.getJSONObject(it) }

    private fun span(row: JSONObject, length: Int, startKey: String = "start_sample", endKey: String = "end_sample"): Span? {
        val start = row.optLong(startKey, -1)
        val end = row.optLong(endKey, -1)
        return if (start >= 0 && end > start && end <= length) Span(start.toInt(), end.toInt()) else null
    }

    private fun references(json: JSONArray?, length: Int): List<Reference> = objects(json).map { row ->
        val range = requireNotNull(span(row, length)) { "Reference outside original PCM" }
        val familySpan = span(row, length, "family_start_sample", "family_end_sample") ?: range
        require(familySpan.contains(range)) { "Reference outside its source activity" }
        val kind = row.getString("kind")
        require(kind in setOf("long", "short")) { "Unknown reference kind" }
        Reference(row.getString("person"), range, row.getString("family"), familySpan, kind)
    }.distinct().sortedBy { it.span.start }

    /** The task snapshot index attests the source; an exported score or display label cannot. */
    internal fun provenanceFailure(row: JSONObject, length: Int, source: String, complete: Boolean): String? {
        if (!complete || source.isBlank()) return "reference_diagnostics_incomplete"
        if (row.optString("source") != source) return "different_or_missing_source"
        val anchor = span(row, length) ?: return "invalid_anchor_range"
        val family = span(row, length, "family_start_sample", "family_end_sample") ?: return "missing_original_family"
        val window = span(row, length, "analysis_window_start", "analysis_window_end") ?: return "missing_analysis_window"
        val track = row.optString("local_track")
        if (!window.contains(family) || !family.contains(anchor) || !track.startsWith("${window.start}:") ||
            row.optString("family") != "$track:${family.start}:${family.end}")
            return "inconsistent_original_ranges"
        val windowId = row.optString("window_id")
        return when (row.optString("kind")) {
            "long" -> if (anchor.length == 48000 && row.optString("evidence") == "original_consumed_long_probe" &&
                windowId == "$source@${anchor.start}:${anchor.end}") null
            else "not_original_consumed_long_probe"
            "short" -> if (anchor.length in SHORT_ANCHOR_LENGTH until 48000 &&
                row.optString("evidence") == "confirmed_group_original_short_member" && row.optString("original_member_key").isNotBlank() &&
                windowId == "${family.start}:${family.end}") null
            else "not_original_short_member"
            else -> "unknown_reference_kind"
        }
    }

    internal fun verifiedMembers(chosen: List<ReferenceKey>, bothModelsPassed: Boolean): Set<ReferenceKey> =
        if (bothModelsPassed && chosen.distinct().size == 3) chosen.toSet() else emptySet()

    private fun referenceKey(row: JSONObject) = ReferenceKey(row.optString("person"), row.optInt("start_sample", -1), row.optInt("end_sample", -1))

    private fun people(data: JSONObject, key: String, references: List<Reference>): Set<String> {
        val requested = data.optJSONArray(key)
        if (requested == null) return references.map { it.person }.toSortedSet()
        return (references.map { it.person } + List(requested.length()) { requested.getString(it) }).toSortedSet()
    }

    private fun independent(refs: List<Reference>, budget: Int): List<Reference> {
        val selected = mutableListOf<Reference>()
        for (ref in refs) {
            if (selected.size == budget) break
            if (selected.none { it.family == ref.family || it.familySpan.overlaps(ref.familySpan) }) selected.add(ref)
        }
        return selected
    }

    fun score(assets: AssetManager, samples: FloatArray, data: JSONObject, config: SpeakerDecisionConfig = SpeakerDecisionConfig()): JSONObject {
        val startTime = System.nanoTime()
        val oracle = references(data.optJSONArray("oracle_refs"), samples.size)
        val hasActual = data.has("actual_refs") && data.has("actual_people")
        val actualRows = objects(data.optJSONArray("actual_refs"))
        val source = data.optString("reference_source")
        val complete = data.optBoolean("reference_diagnostics_complete", false)
        val duplicateMembers = actualRows.filter { it.optString("kind") == "short" }
            .groupBy { it.optString("original_member_key") }
            .filterValues { rows -> rows.map(::referenceKey).distinct().size > 1 }.keys
        val referenceRejections = JSONArray()
        val checkedActual = JSONArray()
        for (row in actualRows) {
            val reason = provenanceFailure(row, samples.size, source, complete)
                ?: "ambiguous_original_short_member".takeIf {
                    row.optString("kind") == "short" && row.optString("original_member_key") in duplicateMembers
                }
            if (reason == null) checkedActual.put(row)
            else referenceRejections.put(referenceKey(row).json().put("reason", reason))
        }
        val actual = references(checkedActual, samples.size)
        val unfilteredPeople = actualRows.map { it.optString("person") }.filter { it.isNotBlank() }
        val conflictingReferences = actual.filter { ref -> actual.any { other ->
            ref.person != other.person && (ref.family == other.family || ref.span.overlaps(other.span))
        } }.toSet()
        val oraclePeople = people(data, "oracle_people", oracle)
        val actualPeople = (people(data, "actual_people", actual) + unfilteredPeople).toSortedSet()
        val ownership = data.optJSONArray("ownership_excluded_refs")?.let { objects(it).map(::referenceKey).toSet() }
        val purity = data.optJSONArray("purity_excluded_refs")?.let { objects(it).map(::referenceKey).toSet() }
        val truthMap = data.optJSONObject("stable_to_truth") ?: data.optJSONObject("actual_to_truth") ?: JSONObject()
        val splitTruth = truthMap.keys().asSequence().mapNotNull { truthMap.opt(it) as? String }
            .groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val vadSegments = data.optJSONArray("vad_segments")?.let { segments ->
            objects(segments).mapNotNull { row -> span(row, samples.size, "vad_start_sample", "vad_end_sample")
                ?: span(row, samples.size) }.sortedBy { it.start }
        }
        val identityMinimum = maxOf(config.strongMatch, config.clusterThreshold)
        val centerMinimum = maxOf(identityMinimum, MIN_CENTER)
        val trackers = linkedMapOf<String, LocalSpeakerTracker>()
        val cache = mutableMapOf<Pair<String, Span>, FloatArray?>()
        val attempts = mutableMapOf<String, Int>()
        var cacheHits = 0

        fun extract(model: String, range: Span): FloatArray? {
            val key = model to range
            if (cache.containsKey(key)) { cacheHits++; return cache[key] }
            val pcm = samples.copyOfRange(range.start, range.end)
            val vector = if (pcm.count { abs(it) >= 0.995f } > 0.01 * pcm.size) null else {
                attempts[model] = (attempts[model] ?: 0) + 1
                trackers.getOrPut(model) { LocalSpeakerTracker(assets, model) }.reviewShortEmbedding(pcm)
            }
            cache[key] = vector
            return vector
        }

        fun scoreArm(refs: List<Reference>, identities: Set<String>, query: Span, event: Span, family: String,
                     truth: String?, mapActual: Boolean, kind: String): JSONObject {
            val familyRefs = refs.filter { it.span.length >= query.length && it.family != family && !it.familySpan.overlaps(event) }
            val selected = identities.associateWith { person -> independent(familyRefs.filter { it.person == person }, FAMILY_BUDGET) }
            val distinctFamilyCounts = JSONObject()
            selected.forEach { (person, entries) -> distinctFamilyCounts.put(person, entries.size) }
            val both = JSONObject()
            val modelPicks = mutableListOf<String>()
            for (model in models) {
                val q = extract(model, query)
                val familyScores = JSONObject()
                val scores = selected.mapNotNull { (person, entries) ->
                    val diagnostics = JSONArray()
                    val votes = entries.mapNotNull { entry ->
                        val crop = entry.span.centerCrop(query.length)
                        val ref = if (q == null) null else extract(model, crop)
                        val value = if (q != null && ref != null) RecurringSpeakerPolicy.cosine(q, ref) else null
                        diagnostics.put(crop.json().put("family", entry.family).put("reference_kind", entry.kind)
                            .put("cosine", value ?: JSONObject.NULL))
                        if (value != null && ref != null) Vote(value, ref) else null
                    }.sortedByDescending { it.score }
                    familyScores.put(person, diagnostics)
                    if (q == null || votes.size < FAMILY_BUDGET) null else {
                        val mean = FloatArray(q.size) { votes[0].vector[it] + votes[1].vector[it] }
                        RecurringSpeakerPolicy.cosine(q, mean)?.let { Score(person, votes[0].score, votes[1].score, it) }
                    }
                }
                val ranked = scores.sortedByDescending { it.independent }
                val missing = identities - scores.map { it.person }.toSet()
                val best = ranked.firstOrNull()
                val others = ranked.drop(1)
                val strongestRival = others.maxOfOrNull { it.strongest }
                val strongestCenterRival = others.maxOfOrNull { maxOf(it.strongest, it.center) }
                val bestMargin = if (best != null && strongestRival != null) best.independent - strongestRival else null
                val centerMargin = if (best != null && strongestCenterRival != null) best.center - strongestCenterRival else null
                val reason = when {
                    q == null -> "query_embedding_unavailable"
                    missing.isNotEmpty() -> "missing_competitor_references"
                    best == null || bestMargin == null || centerMargin == null -> "no_comparable_competitor"
                    best.independent < identityMinimum || best.center < centerMinimum -> "score_below_existing_gate"
                    bestMargin < config.ambiguityMargin || centerMargin < config.ambiguityMargin -> "competition_margin_below_existing_gate"
                    else -> null
                }
                if (reason == null && best != null) modelPicks.add(best.person)
                val resolvedTruth: (String) -> String? = { person ->
                    if (mapActual) (truthMap.opt(person) as? String)?.takeIf { it.isNotBlank() } else person
                }
                val genuine = if (truth == null) null else ranked.firstOrNull { resolvedTruth(it.person) == truth }
                val genuineRival = if (genuine == null) null else ranked.filter { it.person != genuine.person }.maxOfOrNull { it.strongest }
                both.put(model, JSONObject().put("embedding_available", q != null).put("family_scores", familyScores)
                    .put("scores", JSONArray(ranked.map { JSONObject().put("person", it.person).put("strongest", it.strongest)
                        .put("independent", it.independent).put("center", it.center) }))
                    .put("missing_competitor_references", JSONArray(missing.toList()))
                    .put("best", best?.person ?: JSONObject.NULL).put("best_margin", bestMargin ?: JSONObject.NULL)
                    .put("center_margin", centerMargin ?: JSONObject.NULL).put("rejection_reason", reason ?: JSONObject.NULL)
                    .put("correct_target_score", genuine?.independent ?: JSONObject.NULL)
                    .put("correct_target_margin", if (genuine != null && genuineRival != null) genuine.independent - genuineRival else JSONObject.NULL)
                    .put("strongest_rival_to_truth", genuineRival ?: JSONObject.NULL))
            }
            val diagnosticPick = modelPicks.singleOrNull()
            val dual = modelPicks.distinct().singleOrNull()?.takeIf { modelPicks.size == models.size }
            val mapped = if (dual != null && mapActual) truthMap.opt(dual) as? String else dual
            val disposition = when {
                kind == "overlap" -> "overlap_negative_never_assign"
                dual == null -> "dual_model_gate_not_met"
                kind == "unknown" -> "unknown_would_be_accepted"
                truth == null || mapped == null -> "would_accept_identity_truth_unverified"
                mapActual && truth == mapped && truth in splitTruth -> "would_accept_correct_person_ambiguous_stable_id"
                truth == mapped -> "would_accept_correct_identity"
                else -> "would_accept_wrong_identity"
            }
            return JSONObject().put("families_selected_per_person", distinctFamilyCounts).put("models", both)
                .put("single_model_only", diagnosticPick ?: JSONObject.NULL)
                .put("counterfactual_dual_model_id", dual ?: JSONObject.NULL).put("outcome", disposition)
        }

        try {
            val evidenceArms = linkedMapOf("I1" to emptySet<ReferenceKey>())
            if (ownership != null) evidenceArms["I2"] = ownership
            if (purity != null) evidenceArms["I3"] = purity
            if (ownership != null && purity != null) evidenceArms["I4"] = ownership + purity
            val referencePools = linkedMapOf<String, Pair<List<Reference>, List<Reference>>>()
            val integrityTraces = JSONObject()
            var shortGroupChecks = JSONObject()
            val unconflictedActual = actual.filterNot { it in conflictingReferences }
            for ((arm, exclusions) in evidenceArms) {
                val available = unconflictedActual.filterNot { it.key() in exclusions }
                val released = mutableSetOf<ReferenceKey>()
                val armChecks = JSONObject()
                for ((person, candidates) in actual.filter { it.kind == "short" }.groupBy { it.person }) {
                    val members = candidates.filter { it in available }
                    val chosen = independent(members, 3)
                    val scores = JSONObject()
                    var verified = chosen.size == 3
                    if (verified) for (model in models) {
                        val vectors = chosen.map { extract(model, it.span.centerCrop(SHORT_ANCHOR_LENGTH)) }
                        val pairs = JSONArray()
                        for (i in vectors.indices) for (j in i + 1 until vectors.size) {
                            val a = vectors[i]; val b = vectors[j]
                            val score = if (a != null && b != null) RecurringSpeakerPolicy.cosine(a, b) else null
                            pairs.put(JSONObject().put("left_family", chosen[i].family).put("right_family", chosen[j].family)
                                .put("cosine", score ?: JSONObject.NULL))
                            if (score == null || score < centerMinimum) verified = false
                        }
                        scores.put(model, pairs)
                    }
                    val verifiedReferences = verifiedMembers(chosen.map { it.key() }, verified)
                    released.addAll(verifiedReferences)
                    armChecks.put(person, JSONObject().put("original_independent_families", chosen.size)
                        .put("verified_both_models", verified).put("cross_identity_reference_conflict", candidates.any { it in conflictingReferences })
                        .put("available_for_matching", verifiedReferences.isNotEmpty()).put("pair_scores", scores)
                        .put("verified_reference_keys", JSONArray(verifiedReferences.map { it.json() })))
                }
                val longOnly = available.filter { it.kind == "long" }
                val mixed = available.filter { it.kind == "long" || it.key() in released }
                referencePools[arm] = longOnly to mixed
                integrityTraces.put(arm, JSONObject().put("long_refs", longOnly.size).put("verified_short_refs", released.size)
                    .put("requested_mask", JSONArray(exclusions.map { it.json() }))
                    .put("masked_references", JSONArray(unconflictedActual.filter { it.key() in exclusions }.map { it.key().json() }))
                    .put("available_people", JSONArray(mixed.map { it.person }.distinct()))
                    .put("short_group_checks", armChecks))
                if (arm == "I1") shortGroupChecks = armChecks
            }
            val results = JSONArray()
            for (row in objects(data.optJSONArray("queries"))) {
                val event = requireNotNull(span(row, samples.size)) { "Query outside original PCM" }
                val core = span(row, samples.size, "core_start_sample", "core_end_sample")
                require(core == null || event.contains(core)) { "Query core outside event" }
                val kind = row.getString("kind")
                require(kind in setOf("single", "overlap", "unknown")) { "Unknown query kind" }
                val truth = row.opt("truth_person") as? String
                val family = row.getString("family")
                val count = core?.length ?: 0
                val bin = when {
                    count < MIN_QUERY -> "below_0.45s"
                    count < 12800 -> "0.45_to_0.80s"
                    count < 24000 -> "0.80_to_1.50s"
                    else -> "1.50_to_3s"
                }
                val measurement = if (core != null && vadSegments != null) {
                    var end = core.start
                    var total = 0
                    for (vad in vadSegments) {
                        val left = maxOf(end, vad.start)
                        val right = minOf(core.end, vad.end)
                        if (right > left) { total += right - left; end = right }
                    }
                    total
                } else null
                val result = JSONObject(row.toString()).put("query_effective_samples", count).put("duration_bin", bin)
                    .put("silero_speech_samples_inside_core", measurement ?: JSONObject.NULL)
                    .put("silero_speech_ratio_inside_core", if (measurement != null && count > 0) measurement.toDouble() / count else JSONObject.NULL)
                val rejection = when {
                    core == null -> "no_valid_core"
                    count < MIN_QUERY -> "below_existing_embedding_input_minimum"
                    count >= MAX_QUERY -> "outside_short_reply_duration"
                    else -> null
                }
                result.put("rejection_reason", rejection ?: JSONObject.NULL)
                if (rejection == null && core != null) {
                    val arms = JSONObject().put("oracle", scoreArm(oracle, oraclePeople, core, event, family, truth, false, kind))
                    if (hasActual) {
                        val integrityArms = JSONObject()
                        for ((arm, pools) in referencePools) {
                            val scores = JSONObject().put("actual_long_only", scoreArm(pools.first, actualPeople, core, event, family, truth, true, kind))
                                .put("actual_mixed", scoreArm(pools.second, actualPeople, core, event, family, truth, true, kind))
                            integrityArms.put(arm, scores)
                            if (arm == "I1") arms.put("actual_long_only", scores.getJSONObject("actual_long_only"))
                                .put("actual_mixed", scores.getJSONObject("actual_mixed"))
                        }
                        result.put("integrity_arms", integrityArms)
                    }
                    result.put("arms", arms)
                }
                results.put(result)
            }
            return JSONObject().put("mode", "offline_read_only_duration_matched").put("actual_reference_arms_available", hasActual)
                .put("sample_count", samples.size).put("existing_long_groups", JSONArray(actual.filter { it.kind == "long" }.map { it.person }.distinct()))
                .put("short_groups", shortGroupChecks).put("expected_actual_people", JSONArray(actualPeople.toList()))
                .put("reference_source", source).put("reference_diagnostics_complete", complete)
                .put("reference_provenance_rejections", referenceRejections).put("integrity_trials", integrityTraces)
                .put("cross_identity_conflicting_references", JSONArray(conflictingReferences.map {
                    it.span.json().put("person", it.person).put("family", it.family).put("reference_kind", it.kind)
                }))
                .put("existing_gates", JSONObject().put("identity_minimum", identityMinimum).put("center_minimum", centerMinimum)
                    .put("ambiguity_margin", config.ambiguityMargin).put("minimum_query_samples", MIN_QUERY))
                .put("family_budget_per_identity", FAMILY_BUDGET).put("crops_per_family", 1).put("crop_position", "center")
                .put("actual_formal_labels_changed", 0).put("embedding_attempts", JSONObject(attempts)).put("embedding_cache_hits", cacheHits)
                .put("elapsed_ms", (System.nanoTime() - startTime) / 1e6).put("queries", results)
        } finally {
            trackers.values.forEach { it.close() }
        }
    }
}
