"""Check what a runner actually processed against a frozen evaluation manifest."""

import re


SHA256 = re.compile(r"[0-9a-f]{64}\Z")
PCM_PREFIX = "pcm-f32le-16000-v1:"
RAW_PREFIX = "pcm16le-original-v1:"
TRACE_FIELDS = (
    "audio_id", "raw_audio_id", "pcm_view_id", "pcm_preprocessing_id",
    "preprocessing_id", "source_location", "source_time_mapping", "input_format",
    "applied_features", "skip_reasons", "fallback_reasons", "activity_stats",
    "token_stats", "voice_stats", "stage_ms",
)


def file_record(payload, selector=None):
    """Select one local-coordinate file from an Android batch result."""
    results = payload.get("results")
    if not isinstance(results, list):
        return payload
    if selector is None:
        if len(results) != 1:
            raise ValueError("多文件结果须通过result_index指定同一条录音")
        selector = 0
    if type(selector) is not int or not 0 <= selector < len(results):
        raise ValueError("result_index超出结果中的录音范围")
    return results[selector]


def app_trace(record):
    trace = record.get("file_run_trace") or record.get("run_trace")
    trace = dict(trace) if isinstance(trace, dict) else {}
    trace.update({key: record[key] for key in TRACE_FIELDS if key in record})
    return trace or None


def digest(value):
    return value if isinstance(value, str) and SHA256.fullmatch(value) else None


def reported_counts(evidence, record, operations):
    """Prefer the actual model-call log. Check runner and in-app counters separately."""
    actual = operations.get("asr", {}).get("calls")
    declared = evidence.get("asr_decode_calls")
    trace = record.get("continuous_decode_diagnostics") or record.get("decode_plan") or {}
    planned = trace.get("asr_decode_calls", trace.get("actual_decode_calls"))
    by_source = dict(model_log=actual, runner=declared, result=planned)
    valid = [value for value in by_source.values() if type(value) is int and value >= 0]
    consistent = len(set(valid)) <= 1 and all(
        value is None or type(value) is int and value >= 0 for value in by_source.values()
    )
    return dict(by_source, actual=next((value for value in (actual, declared)
                                      if type(value) is int and value >= 0), None),
                status="mismatch" if not consistent else "verified" if actual is not None or declared is not None
                else "unverified")


def check_run(evidence, record, run, operations, expected, app=None):
    missing, mismatches = [], []
    status = record.get("status")
    if status in {"failed", "interrupted", "partial", "cancelled"}:
        mismatches.append("result_not_completed")
    if record.get("reused_checkpoint"):
        missing.append("actual_execution_for_reused_checkpoint")

    def compare(key, observed, wanted, valid):
        if observed is None or wanted is None:
            missing.append(key)
        elif not valid(observed) or not valid(wanted) or observed != wanted:
            mismatches.append(key)

    for key in ("source_revision", "sample_count", "manifest_sha256", "execution_config"):
        valid = {
            "source_revision": lambda value: isinstance(value, str) and bool(value.strip()),
            "sample_count": lambda value: type(value) is int and value > 0,
            "manifest_sha256": digest,
            "execution_config": lambda value: isinstance(value, dict) and bool(value),
        }[key]
        compare(key, evidence.get(key), expected.get(key), valid)
    for reported in (run.get("samples"), record.get("input_samples")):
        if reported is not None and (type(reported) is not int or reported != expected["sample_count"]):
            mismatches.append("sample_count_in_result")
    if app:
        for observed, recorded, label in (
            (evidence.get("source_revision"), app.get("source_revision"), "source_revision_in_result"),
            (evidence.get("execution_config"), app.get("run_config"), "execution_config_in_result"),
            (evidence.get("run_id"), app.get("run_id"), "run_id"),
        ):
            if observed is not None and recorded is not None and observed != recorded:
                mismatches.append(label)
    compare("pcm_view_sha256", evidence.get("pcm_view_sha256"), expected.get("pcm_view_sha256"), digest)
    for key in ("audio_id", "pcm_view_id"):
        source = record.get(key)
        if isinstance(source, str) and source.startswith(PCM_PREFIX):
            view = digest(source[len(PCM_PREFIX):len(PCM_PREFIX) + 64])
            if view and evidence.get("pcm_view_sha256") is not None and evidence["pcm_view_sha256"] != view:
                mismatches.append("pcm_view_in_result")
    reported_raw = evidence.get("raw_pcm_sha256")
    if expected.get("raw_pcm_sha256") is not None:
        compare("raw_pcm_sha256", reported_raw, expected["raw_pcm_sha256"], digest)
    elif reported_raw is not None and not digest(reported_raw):
        mismatches.append("raw_pcm_sha256")
    raw_id = record.get("raw_audio_id")
    if reported_raw is not None and isinstance(raw_id, str) and raw_id.startswith(RAW_PREFIX):
        if digest(raw_id[len(RAW_PREFIX):]) != reported_raw:
            mismatches.append("raw_pcm_in_result")
    compare("model_sha256", evidence.get("model_sha256"), expected.get("model_sha256"),
            lambda wheels: isinstance(wheels, dict) and wheels and all(digest(x) for x in wheels.values()))
    counts = reported_counts(evidence, record, operations)
    if counts["status"] == "mismatch":
        mismatches.append("asr_decode_calls")
    elif counts["actual"] is None:
        missing.append("asr_decode_calls")
    status = "mismatch" if mismatches else "unverified" if missing else "verified"
    return dict(status=status, missing=sorted(set(missing)), mismatches=sorted(set(mismatches)),
                pcm_view_sha256=digest(evidence.get("pcm_view_sha256")),
                raw_pcm_sha256=digest(reported_raw), asr_decode_calls=counts)


def exact_tokens(evidence, plan):
    regions = evidence.get("token_regions")
    if plan is None or not isinstance(regions, list) or len(regions) != len(plan):
        return None
    tokens = []
    for row, (start, end, text) in zip(regions, plan):
        if not isinstance(row, dict) or (row.get("start_sample"), row.get("end_sample"), row.get("text")) != (start, end, text):
            return None
        actual, times = row.get("tokens"), row.get("timestamps")
        if not isinstance(actual, list) or not isinstance(times, list) or len(actual) != len(times):
            return None
        tokens.append((actual, times))
    return tokens
