package org.hotwordtest

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.hotwordtest.AcousticEvidenceIndex.Span
import org.hotwordtest.AcousticEvidenceIndex.Track

/** Read-only desktop replay of task snapshots and raw activity, without ASR rows or reference labels. */
fun main(args: Array<String>) {
 require(args.size==3||args.size==4&&args[3]=="--local-support") {
  "Usage: AcousticConstraintReplay <recording replay directory> <embedding model> <report.json> [--local-support]"
 }
 val folder = File(args[0])
 val saved = JSONArray(File(folder, "snapshot.json").readText(Charsets.UTF_8))
 val raw = JSONObject(File(folder, "result.json").readText(Charsets.UTF_8)).getJSONObject("raw_speech_activity")
 val samples = JSONObject(File(folder, "run.json").readText(Charsets.UTF_8)).getLong("samples")
 val source = raw.getString("source")
 val view = FileSourceIdentity.diagnosticId(source) ?: source
 val config = SpeakerDecisionConfig()
 val state = saved.getJSONObject(saved.length() - 1)
 val vector = saved.getJSONObject(0).optJSONArray("embedding")
  ?: state.optJSONArray("pending")?.optJSONObject(0)?.optJSONArray("embedding")
  ?: state.optJSONArray("short_pending")?.optJSONObject(0)?.optJSONArray("embedding")
  ?: state.optJSONArray("short_groups")?.optJSONObject(0)?.optJSONArray("members")
       ?.optJSONObject(0)?.optJSONArray("embedding")
 require(vector != null) { "回放没有可核查的原音声纹" }
 val registry = SpeakerEvidenceGroups(vector.length(), config)
 registry.restore(saved)
 val (supports, anchors) = registry.acousticSupports(args[1])
 val activityRows = raw.getJSONArray("activities")
 val activities = List(activityRows.length()) { i ->
  val row = activityRows.getJSONObject(i)
  AcousticConstraintGrouping.Activity(
   Track(view, Span(row.getLong("analysis_window_start"), row.getLong("analysis_window_end")), row.getString("local_track")),
   Span(row.getLong("start_sample"), row.getLong("end_sample"))
  )
 }
 val result=AcousticConstraintGrouping.group(view,samples,activities,supports,anchors,config.strongMatch,
  config.ambiguityMargin,limitToAnchorCoverage=args.size==4)
 val audit = supports.audit()
 val conflicts = JSONArray()
 fun support(event: AcousticEvidenceIndex.Event) = JSONObject()
  .put("owner", event.owner.id).put("stage", event.stage.name)
  .put("start_sample", event.span.start).put("end_sample", event.span.end)
  .put("family_start_sample", event.family.start).put("family_end_sample", event.family.end)
 for (conflict in audit.conflicts) {
  conflicts.put(JSONObject().put("left", support(conflict.left)).put("right", support(conflict.right))
   .put("pcm_intersection_samples", (minOf(conflict.left.span.end, conflict.right.span.end) -
    maxOf(conflict.left.span.start, conflict.right.span.start)).coerceAtLeast(0)))
 }
 val timeline = JSONArray()
 for (slice in result.timeline) {
  timeline.put(JSONObject().put("start_sample", slice.span.start).put("end_sample", slice.span.end)
   .put("status", slice.status.name)
   .put("identities", JSONArray(slice.identities.toList()))
   .put("tracks", JSONArray(slice.tracks.map { it.localId })))
 }
 val report = JSONObject().put("samples", samples).put("model", args[1])
  .put("strong_match", config.strongMatch).put("ambiguity_margin", config.ambiguityMargin)
  .put("track_count", activities.map { it.track }.toSet().size)
  .put("available_anchors", anchors.size).put("independent_anchors", result.independentAnchors)
  .put("support_use", JSONObject(audit.use.values.groupingBy { it.name }.eachCount()))
  .put("competing_track_pairs", result.competingTrackPairs).put("joined_components", result.joinedComponents)
  .put("conflicts", conflicts).put("timeline", timeline)
 File(args[2]).writeText(report.toString(2) + "\n", Charsets.UTF_8)
}
