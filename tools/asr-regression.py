"""Run or score paired ASRtestII file replays using a local JSON manifest."""

import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import platform
import re
import subprocess
import unicodedata

from asr_regression_evidence import app_trace, check_run, exact_tokens, file_record


RATE = 16000
SPECIAL = {"待定", "说话人未识别", "多人重叠"}
ID = re.compile(r"[A-Za-z0-9_.-]+\Z")


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def optional_json(path):
    return load(path) if path.is_file() else {}


def normalized(text):
    return "".join(c for c in unicodedata.normalize("NFKC", text).lower() if c.isalnum())


def character_errors(reference, hypothesis):
    reference, hypothesis = normalized(reference), normalized(hypothesis)
    previous = [(i, 0, 0, i) for i in range(len(hypothesis) + 1)]
    for i, expected in enumerate(reference, 1):
        row = [(i, 0, i, 0)]
        for j, actual in enumerate(hypothesis, 1):
            if expected == actual:
                row.append(previous[j - 1])
                continue
            _, s, d, n = previous[j - 1]
            substitute = s + 1, d, n
            _, s, d, n = previous[j]
            delete = s, d + 1, n
            _, s, d, n = row[-1]
            insert = s, d, n + 1
            best = min((substitute, delete, insert), key=lambda edits: (sum(edits), -edits[0]))
            row.append((sum(best), *best))
        previous = row
    total, substitutions, deletions, insertions = previous[-1]
    return dict(reference_chars=len(reference), hypothesis_chars=len(hypothesis), errors=total,
                substitutions=substitutions, deletions=deletions, insertions=insertions,
                cer=total / len(reference) if reference else None)


def rttm(path, samples, recording=None):
    spans = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        fields = line.split()
        if not fields or fields[0] != "SPEAKER" or (recording and fields[1] != recording):
            continue
        start, duration = map(float, fields[3:5])
        begin, end = max(0, round(start * RATE)), min(samples, round((start + duration) * RATE))
        if begin < end:
            spans.append((begin, end, fields[7]))
    return sorted(spans)


def speaker(row):
    display = row.get("speaker_display")
    if display == "多人重叠":
        return "overlap"
    value = row.get("stable_speaker_id")
    if value is None:
        value = row.get("speaker_id")
    if value is None:
        value = display
    return str(value) if value is not None and str(value).strip() and value not in SPECIAL else "unknown"


def labelled_rows(rows, samples):
    result = []
    for row in rows:
        if not row.get("text", "").strip():
            continue
        start, end = row["start_sample"], row["end_sample"]
        if not (0 <= start < end <= samples):
            raise ValueError(f"输出行越过原音范围: {start}–{end} / {samples}")
        result.append((start, end, speaker(row)))
    return result


def intervals(span_sets):
    events = defaultdict(list)
    for track, spans in enumerate(span_sets):
        for start, end, owner in spans:
            events[start].append((track, owner, 1))
            events[end].append((track, owner, -1))
    state = [Counter() for _ in span_sets]
    previous = None
    for position, changes in sorted(events.items()):
        if previous is not None and previous < position:
            yield previous, position, tuple(set(active) for active in state)
        for track, owner, delta in changes:
            state[track][owner] += delta
            if not state[track][owner]:
                del state[track][owner]
        previous = position


def match_ids(confusion):
    """Maximum-weight one-to-one matching. Zero-padding lets either side remain unmapped."""
    system = sorted({left for left, _ in confusion})
    people = sorted({right for _, right in confusion})
    size = max(len(system), len(people))
    weights = [[confusion.get((a, b), 0) for b in people] + [0] * (size - len(people)) for a in system]
    weights.extend([[0] * size for _ in range(size - len(weights))])
    u, v, matched, path = ([0] * (size + 1) for _ in range(4))
    for row in range(1, size + 1):
        matched[0] = row
        col = 0
        distances = [float("inf")] * (size + 1)
        used = [False] * (size + 1)
        while True:
            used[col] = True
            linked = matched[col]
            for j in range(1, size + 1):
                if used[j]:
                    continue
                cost = -weights[linked - 1][j - 1] - u[linked] - v[j]
                if cost < distances[j]:
                    distances[j], path[j] = cost, col
            next_col = min((j for j in range(1, size + 1) if not used[j]), key=distances.__getitem__)
            delta = distances[next_col]
            for j in range(size + 1):
                if used[j]:
                    u[matched[j]] += delta
                    v[j] -= delta
                else:
                    distances[j] -= delta
            col = next_col
            if matched[col] == 0:
                break
        while col:
            previous = path[col]
            matched[col] = matched[previous]
            col = previous
    return {system[row - 1]: people[j - 1] for j, row in enumerate(matched[1:], 1)
            if 0 < row <= len(system) and j <= len(people) and weights[row - 1][j - 1]}


def confusion_for(reference, hypothesis, prefer_solo=True):
    matrix = Counter()
    for start, end, (truth, assigned) in intervals((reference, hypothesis)):
        if prefer_solo and len(truth) != 1:
            continue
        for worker in assigned - {"unknown", "overlap"}:
            for person in truth:
                matrix[worker, person] += end - start
    return matrix


def visible_state(truth, labels, mapping):
    identified = labels - {"unknown", "overlap"}
    if len(truth) > 1:
        if len(identified) == 1:
            return "overlap_single"
        return "overlap_marked" if "overlap" in labels or len(identified) > 1 else "overlap_unassigned"
    if not truth:
        return "unannotated"
    if len(identified) > 1 or "overlap" in labels:
        return "solo_marked_overlap"
    if not identified:
        return "unknown" if labels else "absent"
    if any(label not in mapping for label in identified):
        return "unmapped"
    return "correct" if {mapping.get(label) for label in identified} == truth else "wrong"


def display_comparison(reference, arms, mappings):
    totals = [Counter(), Counter()]
    changes = []
    for start, end, (truth, first, second) in intervals((reference, *arms)):
        states = [visible_state(truth, labels, mapping) for labels, mapping in zip((first, second), mappings)]
        for counts, state in zip(totals, states):
            counts[state] += end - start
        if states[0] != states[1] and truth:
            changes.append(dict(start_sample=start, end_sample=end, truth=sorted(truth), states=states,
                                ids=[sorted(first), sorted(second)]))
    short_turns = []
    for i, (start, end, person) in enumerate(reference):
        if end - start > RATE:
            continue
        adjacent = reference[max(0, i - 1):i] + reference[i + 1:i + 2]
        if not any(other != person and a <= end + RATE // 2 and b >= start - RATE // 2 for a, b, other in adjacent):
            continue
        changed = [index for index, row in enumerate(changes)
                   if row["start_sample"] < end and row["end_sample"] > start]
        short_turns.append(dict(start_sample=start, end_sample=end, person=person, change_indices=changed))
    return dict(samples=[dict(x) for x in totals], changes=changes, short_turns=short_turns)


def diarization(reference, hypothesis):
    mapping = match_ids(confusion_for(reference, hypothesis, prefer_solo=False))
    totals = Counter()
    for start, end, (truth, speakers) in intervals((reference, hypothesis)):
        duration = end - start
        correct = len(truth & {mapping.get(label) for label in speakers})
        totals["reference_speaker_samples"] += len(truth) * duration
        totals["missed_samples"] += max(0, len(truth) - len(speakers)) * duration
        totals["false_alarm_samples"] += max(0, len(speakers) - len(truth)) * duration
        totals["confused_samples"] += (min(len(truth), len(speakers)) - correct) * duration
    reference_samples = totals["reference_speaker_samples"]
    errors = sum(totals[key] for key in ("missed_samples", "false_alarm_samples", "confused_samples"))
    return dict(totals, der=errors / reference_samples if reference_samples else None,
                collar_samples=0, include_overlap=True)


def raw_plan(result):
    trace = result.get("continuous_decode_diagnostics") or result.get("decode_plan")
    if trace is None:
        return None
    return [(row["start_sample"], row["end_sample"], row.get("raw_text", row.get("text")))
            for row in trace["regions"]]


def read_arm(folder, samples, selector=None, strict=False):
    payload = load(folder / "result.json")
    result = file_record(payload, selector)
    if result.get("sample_rate", RATE) != RATE:
        raise ValueError(f"需要16kHz原始采样坐标: {folder}")
    run = optional_json(folder / "run.json")
    if not strict and run.get("samples", result.get("input_samples", samples)) != samples:
        raise ValueError(f"回放读取了不同的样本数量: {folder}")
    runtime = optional_json(folder / "model-metrics.json")
    if runtime.get("errors"):
        raise ValueError(f"模型回放有错误，详见 {folder / 'model-metrics.json'}")
    rows = result.get("speaker_turn_transcripts", result.get("segments", []))
    full = result.get("continuous_text_original")
    if full is None:
        full = result.get("text", "") if not rows else "".join(row.get("text", "") for row in rows)
    metrics = dict(timing=run, operations=runtime.get("operations", {}),
                   trace=app_trace(result), run_id=payload.get("run_id"), run_config=payload.get("run_config"),
                   source_revision=payload.get("commit"), batch_stage_ms=payload.get("stage_ms") if result is not payload else None,
                   rtf=run["seconds"] * RATE / samples if "seconds" in run else None)
    input_count = result.get("input_samples") or run.get("samples")
    row_limit = max(samples, input_count) if strict and type(input_count) is int else samples
    trace = app_trace(result)
    file_ms = trace.get("stage_ms", {}).get("file_pipeline") if trace and isinstance(trace.get("stage_ms"), dict) else None
    if "seconds" not in run and type(file_ms) in (float, int) and file_ms >= 0:
        metrics["rtf"] = file_ms * RATE / (1000 * samples)
    return result, labelled_rows(rows, row_limit), full, metrics


def manifest_paths(root, config, contents):
    paths = {}
    named = {f"case:{case['id']}:{key}": case[key]
             for case in config["cases"] for key in ("input", "reference_text", "reference_rttm") if key in case}
    for arm, spec in config["arms"].items():
        named.update({f"model:{arm}:{key}": value for key, value in spec.get("models", {}).items()})
    digests = {}
    for label, value in named.items():
        path = (root / value).resolve(strict=True)
        if contents and path not in digests:
            with path.open("rb") as source:
                digests[path] = hashlib.file_digest(source, "sha256").hexdigest()
        paths[label] = dict(path=str(path), bytes=path.stat().st_size, sha256=digests.get(path))
    return paths


def coverage(spans, left, right):
    return [(max(start, left), min(end, right), owner) for start, end, owner in spans
            if start < right and end > left]


def window_text(regions, left, right):
    crossing = sum(start < left < end or start < right < end for start, end, _ in regions)
    text = "".join(value or "" for start, end, value in regions if start >= left and end <= right)
    return text, crossing


def expected_evidence(case, name, arm, manifest_sha, artifacts):
    metadata = arm.get("metadata", {})
    measured = {key: artifacts[f"model:{name}:{key}"]["sha256"] for key in arm.get("models", {})}
    declared = metadata.get("model_sha256")
    if measured and all(measured.values()) and declared is not None and measured != declared:
        raise ValueError(f"{name}模型文件与锁定的model_sha256不一致")
    views = case.get("pcm_view_sha256_by_arm", {})
    return dict(source_revision=metadata.get("source_revision"),
                sample_count=case["samples"], manifest_sha256=manifest_sha,
                execution_config=metadata.get("execution_config"),
                pcm_view_sha256=views.get(name, case.get("pcm_view_sha256")),
                raw_pcm_sha256=case.get("raw_pcm_sha256"),
                model_sha256=declared if declared is not None else measured if measured and all(measured.values()) else None)


def run_case(root, output, case, arms, execute, strict=False, manifest_sha=None, artifacts=None):
    name, samples = case["id"], case["samples"]
    if not ID.fullmatch(name) or name in {".", ".."} or not isinstance(samples, int) or samples <= 0:
        raise ValueError("case id或samples无效")
    paths = []
    for arm, config in arms.items():
        if not ID.fullmatch(arm) or arm in {".", ".."}:
            raise ValueError("arm id无效")
        new_dir = (output / arm / name).resolve()
        folder = (root / config["results"].format(case=name)).resolve() if "results" in config else new_dir
        if execute and "argv" in config:
            folder.mkdir(parents=True, exist_ok=True)
            if (folder / "result.json").exists():
                raise FileExistsError(f"保护已有的结果，请使用新输出目录: {folder}")
            values = dict(case=name, arm=arm, input=str((root / case["input"]).resolve(strict=True)), output=str(folder),
                          manifest_sha256=manifest_sha or "")
            with (folder / "runner.log").open("wb") as log:
                subprocess.run([arg.format_map(values) for arg in config["argv"]], cwd=root,
                               stdout=log, stderr=subprocess.STDOUT, check=True)
        paths.append(folder)
    runs = [read_arm(folder, samples, case.get("result_index"), strict) for folder in paths]
    report = dict(result_directories=[str(folder) for folder in paths], runtime=[item[3] for item in runs])
    left, right = (raw_plan(item[0]) for item in runs)
    report["exact_raw_plan_and_text"] = left == right if left is not None and right is not None else None
    if strict:
        report["decode_plan_status"] = "unverified" if left is None or right is None else "verified"
        credentials = [optional_json(folder / "run-evidence.json") for folder in paths]
        checks = [check_run(credentials[i], item[0], item[3]["timing"], item[3]["operations"],
                            expected_evidence(case, arm, arms[arm], manifest_sha, artifacts), app=item[3])
                  for i, (arm, item) in enumerate(zip(arms, runs))]
        views = [check["pcm_view_sha256"] for check in checks]
        equal_view = views[0] == views[1] if all(views) else None
        status = ("mismatch" if any(check["status"] == "mismatch" for check in checks)
                  or (case.get("same_pcm_required", True) and equal_view is False)
                  else "verified" if all(check["status"] == "verified" for check in checks) else "unverified")
        report["run_evidence"] = dict(status=status, actual_pcm_equal=equal_view, arms=checks)
        actual_counts = [check["asr_decode_calls"]["actual"] for check in checks]
        report["exact_asr_decode_calls"] = actual_counts[0] == actual_counts[1] if None not in actual_counts else None
        tokens = [exact_tokens(credential, plan) for credential, plan in zip(credentials, (left, right))]
        report["exact_tokens_and_timestamps"] = tokens[0] == tokens[1] if None not in tokens else None
        if status == "mismatch":
            report["evaluation_status"] = "blocked_by_run_evidence"
            return report

    declared_range = case.get("evaluation_range", {})
    begin = declared_range.get("start_sample", 0)
    end = declared_range.get("end_sample", case.get("reference_text_end_sample", samples) if strict else samples)
    if type(begin) is not int or type(end) is not int or not 0 <= begin < end <= samples:
        raise ValueError(f"共同评估区间不在音频范围内: {name}")
    report["evaluation_range"] = dict(start_sample=begin, end_sample=end)
    predicted = [coverage(item[1], begin, end) for item in runs]
    if "reference_text" in case:
        text = (root / case["reference_text"]).read_text(encoding="utf-8-sig")
        boundary = case.get("reference_text_end_sample", end)
        if type(boundary) is not int or not begin < boundary <= end:
            raise ValueError(f"人工稿截止采样点不在音频范围内: {name}")
        if begin == 0 and boundary == samples:
            report["cer"] = [character_errors(text, item[2]) for item in runs]
        else:
            regions = [plan if plan is not None and item[0].get("file_asr_alignment") != "legacy_fallback" else [
                (row["start_sample"], row["end_sample"], row.get("text"))
                for row in item[0].get("speaker_turn_transcripts", item[0].get("segments", []))
            ] for plan, item in zip((left, right), runs)]
            hypotheses, crossings = zip(*(window_text(rows, begin, boundary) for rows in regions))
            report["cer_crossing_regions_excluded"] = list(crossings)
            if strict and any(crossings):
                report["cer"] = None
                report["cer_status"] = "unverified_crossing_reference_boundary"
            else:
                report["cer"] = [character_errors(text, hypothesis) for hypothesis in hypotheses]
        report["cer_reference_end_sample"] = boundary
    if "reference_rttm" in case:
        truth = coverage(rttm(root / case["reference_rttm"], samples, case.get("recording")), begin, end)
        if not truth:
            raise ValueError(f"人工RTTM在计分范围内没有记录: {name}")
        confusion = [confusion_for(truth, hypothesis) for hypothesis in predicted]
        frozen = case.get("identity_mappings", {})
        mappings = [frozen[arm] if arm in frozen else match_ids(matrix) for arm, matrix in zip(arms, confusion)]
        report["identity_mapping_source"] = ["manifest" if arm in frozen else "maximum_solo_overlap" for arm in arms]
        report["identity_mapping"] = mappings
        report["identity_fragments"] = [dict(Counter(max((pair for pair in matrix if pair[0] == label),
                                                         key=matrix.__getitem__)[1]
                                                        for label in {pair[0] for pair in matrix}))
                                        for matrix in confusion]
        report["display"] = display_comparison(truth, predicted, mappings)
        report["der"] = [diarization(truth, coverage(rttm(folder / "tracks.rttm", samples), begin, end))
                         if (folder / "tracks.rttm").is_file() else None for folder in paths]
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("output", type=Path, help="仓库外的报告与运行目录")
    parser.add_argument("--execute", action="store_true", help="运行可信本地清单的argv，否则读取已有结果")
    parser.add_argument("--fingerprint", action="store_true", help="冻结本轮源音、标注和模型的SHA-256，每个文件只读取一次")
    parser.add_argument("--strict", action="store_true", help="按运行凭据验证输入、配置、模型和实测调用")
    args = parser.parse_args()
    root = args.manifest.resolve().parent
    config = load(args.manifest)
    if len(config["arms"]) != 2 or not config["cases"] or len({item["id"] for item in config["cases"]}) != len(config["cases"]):
        parser.error("需要两个对照臂和至少一条不重复的录音")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    config_bytes = json.dumps(config, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    manifest_sha = hashlib.sha256(config_bytes).hexdigest() if args.fingerprint or args.strict else None
    artifacts = manifest_paths(root, config, args.fingerprint)
    metadata = {name: spec.get("metadata", {}) for name, spec in config["arms"].items()}
    report = dict(arm_order=list(config["arms"]), arm_metadata=metadata,
                  host=dict(platform=platform.platform(), python=platform.python_version()),
                  input_artifacts=artifacts,
                  cases={case["id"]: run_case(root, output, case, config["arms"], args.execute,
                                             args.strict, manifest_sha, artifacts)
                         for case in config["cases"]})
    if manifest_sha:
        report["manifest_sha256"] = manifest_sha
    result = output / "paired-report.json"
    result.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(result)
    if args.strict:
        cases = report["cases"].values()
        if any(case["run_evidence"]["status"] == "mismatch" for case in cases):
            return 2
        if any(case["run_evidence"]["status"] != "verified" or case["decode_plan_status"] != "verified"
               or case.get("cer_status") for case in cases):
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
