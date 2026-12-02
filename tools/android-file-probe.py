"""Collect real Android debug output for the existing strict paired scorer."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time
from uuid import uuid4

from asr_regression_evidence import PCM_PREFIX, RAW_PREFIX, SHA256, digest, file_record


PACKAGE = "org.hotwordtest"


def write(out, name, value):
    (out / name).write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def run(args):
    out = args.output.resolve()
    repo = Path(__file__).resolve().parents[1]
    if out.is_relative_to(repo):
        raise ValueError("运行记录应放在仓库外")
    out.mkdir(parents=True, exist_ok=True)
    if any(item.name != "runner.log" for item in out.iterdir()):
        raise FileExistsError("请选择新的运行目录，避免覆盖已有结果")

    def adb(*argv, timeout=30):
        return subprocess.run([args.adb, *argv], check=True, capture_output=True, timeout=timeout).stdout

    devices = [row.split()[0] for row in adb("devices").decode().splitlines()[1:]
               if len(row.split()) >= 2 and row.split()[1] == "device"]
    if not devices or args.serial and args.serial not in devices:
        write(out, "device.json", {"status": "device_not_available"})
        print("device_not_available")
        return 3
    if args.serial is None and len(devices) != 1:
        raise ValueError("检测到多台设备，请用--serial指定内测机")
    serial = args.serial or devices[0]

    def call(*argv, timeout=30):
        return adb("-s", serial, *argv, timeout=timeout)

    package = call("shell", "dumpsys", "package", PACKAGE).decode(errors="replace")
    if not re.search(r"\bDEBUGGABLE\b", package):
        raise ValueError("测试机未安装InternalProbe构建")
    user = call("shell", "am", "get-current-user").decode().strip()
    if not user.isdecimal():
        raise ValueError("无法确定Android当前用户")
    fixture = args.input.resolve(strict=True)
    suffix = fixture.suffix.lower()
    if suffix not in {".wav", ".zip"}:
        raise ValueError("测试输入须为WAV或ZIP")
    directory = f"/storage/emulated/{user}/Android/data/{PACKAGE}/files"
    run_id = uuid4().hex
    fixture_name = f"probe-{run_id}{suffix}"
    call("shell", "mkdir", "-p", directory)
    call("push", str(fixture), f"{directory}/{fixture_name}", timeout=180)
    for service in ("meminfo", "thermalservice", "battery"):
        command = (service, PACKAGE) if service == "meminfo" else (service,)
        (out / f"{service}-before.txt").write_bytes(call("shell", "dumpsys", *command))
    launch = call("shell", "am", "start", "-W", "--user", user, "--activity-new-task", "--activity-clear-task",
                  "-n", f"{PACKAGE}/.MainActivity", "--ez", "batchProbe", "true",
                  "--ez", "probeDisplayReviews", "true", "--ez", "probeNoHotwords", "true",
                  "--es", "probeInput", fixture_name, "--es", "probeRunId", run_id,
                  "--es", "probeManifestSha256", args.manifest_sha256,
                  "--ez", "probeFreshQualityVad", str(args.fresh_quality_vad).lower(),
                  "--ez", "probeEmbeddingCache", str(args.embedding_cache).lower(),
                  "--ez", "probeKnownIdentityRecovery", str(args.known_identity_mode is not None).lower(),
                  "--es", "probeKnownIdentityMode", args.known_identity_mode or "B0",
                  "--ez", "probeWavAntialias", str(args.antialias).lower(), timeout=60)
    (out / "launch.txt").write_bytes(launch)
    remote = f"{directory}/batch-result-{run_id}.json"
    deadline = time.monotonic() + args.timeout
    while time.monotonic() < deadline:
        if call("shell", f"if test -s {remote}; then echo ready; fi").strip() == b"ready":
            break
        time.sleep(2)
    else:
        raise TimeoutError("未收到带匹配运行ID的Android结果")
    result = json.loads(call("exec-out", "cat", remote))
    write(out, "result.json", result)
    proof = result.get("android_probe_evidence")
    if (result.get("run_id") != run_id or not isinstance(proof, dict) or proof.get("run_id") != run_id
            or proof.get("manifest_sha256") != args.manifest_sha256):
        raise ValueError("Android结果缺本次运行凭据")
    record = file_record(result, args.index)
    if record.get("status") != "completed" or record.get("reused_checkpoint"):
        raise ValueError("尚未完成所选录音的实际推理")
    view = record.get("pcm_view_id", "")
    raw = record.get("raw_audio_id", "")
    sample_count = record.get("input_samples")
    if not isinstance(view, str) or not view.startswith(PCM_PREFIX) or not digest(view[len(PCM_PREFIX):].split(":")[0]):
        raise ValueError("Android结果缺实际PCM视图标识")
    if type(sample_count) is not int or sample_count <= 0:
        raise ValueError("Android结果缺实际输入采样数")
    decoded = record.get("decode_plan", {}).get("actual_decode_calls")
    if type(decoded) is not int or decoded < 0:
        raise ValueError("Android结果缺实际解码记录")
    proof.update(sample_count=sample_count, pcm_view_sha256=view[len(PCM_PREFIX):].split(":")[0],
                 raw_pcm_sha256=digest(raw[len(RAW_PREFIX):]) if isinstance(raw, str) and raw.startswith(RAW_PREFIX) else None,
                 asr_decode_calls=decoded, token_regions=record.get("token_regions"))
    write(out, "run-evidence.json", proof)
    operations = {name: {"calls": count} for name, count in record.get("native_operations", {}).items()}
    operations["asr"] = {"calls": decoded}
    write(out, "model-metrics.json", {"operations": operations})
    for service in ("meminfo", "thermalservice", "battery"):
        command = (service, PACKAGE) if service == "meminfo" else (service,)
        (out / f"{service}-after.txt").write_bytes(call("shell", "dumpsys", *command))
    print(out)
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial")
    parser.add_argument("--index", type=int, help="ZIP中该次计分文件的零起始序号")
    parser.add_argument("--timeout", type=int, default=900)
    parser.add_argument("--manifest-sha256", required=True)
    parser.add_argument("--fresh-quality-vad", action="store_true")
    parser.add_argument("--embedding-cache", action="store_true")
    parser.add_argument("--antialias", action="store_true")
    parser.add_argument("--known-identity-mode", choices=("B0", "P1", "R1", "R2"))
    args = parser.parse_args()
    if not SHA256.fullmatch(args.manifest_sha256) or args.timeout < 1:
        parser.error("运行清单指纹或超时设置无效")
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
