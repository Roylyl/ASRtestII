"""Collect real Android debug output for the existing strict paired scorer."""
import argparse
import json
import math
from pathlib import Path
import re
import subprocess
from threading import Event, Thread
import time
from uuid import uuid4

from asr_regression_evidence import PCM_PREFIX, RAW_PREFIX, SHA256, digest, file_record


PACKAGE = "org.hotwordtest"
MODES = ("B0", "P1", "P1A", "P1B", "P1C", "P1D", "R1", "R2")
RUNTIME_SCRIPT = f"""
echo __ASR_IDENT__
pid=$(pidof -s {PACKAGE})
echo "$pid"
echo __ASR_MEM__
if [ -n "$pid" ]; then dumpsys -t 2 meminfo "$pid"; fi
echo __ASR_CPU__
if [ -n "$pid" ]; then dumpsys -t 2 cpuinfo | grep -F " $pid/{PACKAGE}:"; fi
echo __ASR_THERMAL__
dumpsys -t 2 thermalservice
echo __ASR_BATTERY__
dumpsys -t 2 battery
echo __ASR_CURRENT__
cat /sys/class/power_supply/battery/current_now 2>/dev/null
echo __ASR_VOLTAGE__
cat /sys/class/power_supply/battery/voltage_now 2>/dev/null
exit 0
"""


def parse_runtime_sample(output):
    parts = re.split(r"^__ASR_([A-Z]+)__\s*$", output, flags=re.MULTILINE)
    sections = dict(zip(parts[1::2], parts[2::2]))

    def metric(section, pattern, convert=int):
        match = re.search(pattern, sections.get(section, ""), re.MULTILINE)
        return convert(match[1]) if match else None

    pid = metric("IDENT", r"^\s*(\d+)\s*$")
    pss = metric("MEM", r"\bTOTAL PSS:\s*(\d+)")
    if pss is None:
        pss = metric("MEM", r"^[ \t]*TOTAL[ \t]+(\d+)[ \t]+\d+")
    heap = re.search(r"^[ \t]*Native Heap[ \t]+((?:\d+[ \t]+){6,}\d+)[ \t]*$",
                     sections.get("MEM", ""), re.MULTILINE)
    cpu = metric("CPU", rf"^[ \t]*(\d+(?:\.\d+)?)%\s+{pid}/{re.escape(PACKAGE)}:", float) if pid else None
    battery_temperature = metric("BATTERY", r"^\s*temperature:\s*(-?\d+)")
    battery_status = metric("BATTERY", r"^\s*status:\s*(\d+)")
    current = metric("CURRENT", r"^\s*(-?\d+)\s*$")
    voltage = metric("VOLTAGE", r"^\s*(\d+)\s*$")
    return {
        "pid": pid,
        "pss_kb": pss,
        "native_heap_alloc_kb": int(heap[1].split()[-2]) if heap else None,
        "app_cpu_percent": cpu,
        "thermal_status": metric("THERMAL", r"^\s*(?:Current )?Thermal [Ss]tatus:\s*(\d+)"),
        "battery_temperature_c": battery_temperature / 10 if battery_temperature is not None else None,
        "battery_discharge_power_mw": (abs(current) * voltage / 1e9
                                       if battery_status == 3 and current is not None and voltage else None),
    }


def collect_runtime_samples(out, call, stop, started, interval, samples):
    with (out / "runtime-samples.jsonl").open("w", encoding="utf-8") as stream:
        while not stop.is_set():
            elapsed = time.monotonic() - started
            sample = {"elapsed_seconds": elapsed}
            try:
                output = call("shell", RUNTIME_SCRIPT, timeout=8).decode(errors="replace")
                sample.update(parse_runtime_sample(output))
            except (OSError, subprocess.SubprocessError) as error:
                sample["error"] = type(error).__name__
            sample["collection_seconds"] = time.monotonic() - started - elapsed
            samples.append(sample)
            stream.write(json.dumps(sample, ensure_ascii=False) + "\n")
            stream.flush()
            stop.wait(max(0, interval - sample["collection_seconds"]))


def summarize_runtime_samples(samples, interval):
    fields = {
        "peak_sampled_pss_kb": "pss_kb",
        "peak_sampled_native_heap_alloc_kb": "native_heap_alloc_kb",
        "peak_sampled_app_cpu_percent": "app_cpu_percent",
        "peak_sampled_thermal_status": "thermal_status",
        "peak_sampled_battery_temperature_c": "battery_temperature_c",
        "peak_sampled_battery_discharge_power_mw": "battery_discharge_power_mw",
    }
    valid_counts = {}
    result = {"sample_count": len(samples), "sample_interval_seconds": interval,
              "failed_samples": sum("error" in sample for sample in samples),
              "capture_scope": "activity_launch_to_result", "cancel_latency_ms": None,
              "power_scope": "battery_discharge_proxy_when_available",
              "timing_note": "ADB sampling may perturb runtime timing"}
    for peak, field in fields.items():
        values = [sample[field] for sample in samples if sample.get(field) is not None]
        result[peak] = max(values, default=None)
        valid_counts[field] = len(values)
    result["available_samples_by_metric"] = valid_counts
    return result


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
    remote = f"{directory}/batch-result-{run_id}.json"
    samples = []
    stop = Event()
    started = time.monotonic()
    sampler = Thread(target=collect_runtime_samples, args=(out, call, stop, started, args.sample_interval, samples))
    sampler.start()
    try:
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
        deadline = time.monotonic() + args.timeout
        while time.monotonic() < deadline:
            if call("shell", f"if test -s {remote}; then echo ready; fi").strip() == b"ready":
                break
            time.sleep(2)
        else:
            raise TimeoutError("未收到带匹配运行ID的Android结果")
    finally:
        stop.set()
        sampler.join()
        write(out, "runtime-metrics.json", summarize_runtime_samples(samples, args.sample_interval))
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
    parser.add_argument("--known-identity-mode", choices=MODES)
    parser.add_argument("--sample-interval", type=float, default=5, help="运行期间ADB采样间隔秒数")
    args = parser.parse_args()
    if not SHA256.fullmatch(args.manifest_sha256) or args.timeout < 1:
        parser.error("运行清单指纹或超时设置无效")
    if not math.isfinite(args.sample_interval) or args.sample_interval < 1:
        parser.error("ADB采样间隔须为至少1秒的有限数")
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
