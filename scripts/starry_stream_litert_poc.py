#!/usr/bin/env python3
"""StarryStream v1 LiteRT/TFLite POC: convert PyTorch wrapper to TFLite, verify FP32/int8 parity, benchmark."""
from __future__ import annotations

import argparse
import hashlib
import itertools
import json
import platform
import statistics
import sys
import time
import traceback
from pathlib import Path

import numpy as np

STATE_NAMES = ("in_delay", "s1", "s2", "s3", "bn_conv", "bn_gru", "la_k", "la_v", "la_valid")
STATE_SHAPES = (
    (1, 12, 2080), (1, 4, 768, 32), (1, 4, 352, 64), (1, 4, 96, 192),
    (1, 32, 96, 192), (1, 8, 96, 192), (1, 384, 64, 64), (1, 384, 64, 64), (1, 1, 1, 64),
)
STFT_SHAPE = (1, 4, 2049, 2)
VOCAL_PROB_SHAPE = (1, 1, 2)
EXPECTED_INPUT_SHAPES = [STFT_SHAPE] + list(STATE_SHAPES)
EXPECTED_OUTPUT_SHAPES = [STFT_SHAPE, VOCAL_PROB_SHAPE] + list(STATE_SHAPES)
EXPECTED_CPK_SHA256 = "c02853ad16d929073114a53f604706ac026f42037acb8d623bfad4ed222e247b"
PARITY_CHUNK_COUNT = 16
BENCH_THREADS = (1, 2)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def synth_stft() -> np.ndarray:
    i = np.arange(int(np.prod(STFT_SHAPE)), dtype=np.float64)
    x = i * 0.0137
    return (np.sin(x) * 0.08 + np.sin(x * 0.173) * 0.05).astype(np.float32).reshape(STFT_SHAPE)


def load_audio_chunks(path: Path, tail_seconds: float = 2.0) -> list[np.ndarray]:
    import soundfile as sf
    data, sr = sf.read(str(path), dtype="float32", always_2d=True)
    if sr != 44100:
        raise ValueError(f"{path}: sample rate {sr} != 44100")
    mix = np.ascontiguousarray(data.T.astype(np.float32))
    tail = mix[:, max(0, mix.shape[1] - int(tail_seconds * 44100)):]
    n = tail.shape[1]
    delay = 6144
    pad_rem = (2048 - ((n + delay) % 2048)) % 2048
    ext = np.pad(tail, ((0, 0), (0, delay + pad_rem)), mode="constant").astype(np.float32)
    win = 0.5 - 0.5 * np.cos(2.0 * np.pi * np.arange(4096) / 4096)
    chunks = []
    in_buf = np.zeros((2, 4096 - 1024), dtype=np.float32)
    for pos in range(0, ext.shape[1], 2048):
        ch = ext[:, pos:pos + 2048]
        cat = np.concatenate([in_buf, ch], axis=1)
        in_buf = cat[:, -(4096 - 1024):]
        arr = np.empty((1, 4, 2049, 2), dtype=np.float32)
        for k in range(2):
            fr = cat[:, k * 1024:k * 1024 + 4096] * win
            spec = np.fft.rfft(fr, axis=1) / np.sqrt(4096)
            arr[0, 0, :, k] = spec[0].real
            arr[0, 1, :, k] = spec[0].imag
            arr[0, 2, :, k] = spec[1].real
            arr[0, 3, :, k] = spec[1].imag
        chunks.append(arr)
    return chunks


def find_perm(expected, actual):
    expected = tuple(int(x) for x in expected)
    actual = tuple(int(x) for x in actual)
    if len(expected) != len(actual):
        return None
    if expected == actual:
        return tuple(range(len(expected)))
    for cand in ((0, 2, 3, 1), (0, 2, 1)):
        if len(cand) == len(expected) and tuple(expected[i] for i in cand) == actual:
            return cand
    for p in itertools.permutations(range(len(expected))):
        if tuple(expected[i] for i in p) == actual:
            return p
    return None


def inverse_perm(p):
    inv = [0] * len(p)
    for i, v in enumerate(p):
        inv[v] = i
    return tuple(inv)


def make_interpreter(path: Path, threads: int = 2):
    from ai_edge_litert.interpreter import Interpreter
    interp = Interpreter(model_path=str(path), num_threads=threads)
    interp.allocate_tensors()
    return interp


def match_io(interp):
    """Match TFLite inputs/outputs to expected order by name where available, else by shape/order."""
    in_d = interp.get_input_details()
    out_d = interp.get_output_details()
    errs = []
    in_roles = [None] * len(in_d)
    used = set()
    for i, d in enumerate(in_d):
        nm = d["name"].split(":")[0].lower()
        if "stft" in nm:
            in_roles[i] = 0
            used.add(0)
    for i, d in enumerate(in_d):
        if in_roles[i] is not None:
            continue
        nm = d["name"].split(":")[0].lower()
        for j, s in enumerate(STATE_NAMES, start=1):
            if s in nm and j not in used:
                in_roles[i] = j
                used.add(j)
                break
    for i, d in enumerate(in_d):
        if in_roles[i] is not None:
            continue
        actual = tuple(int(x) for x in d["shape"])
        cands = [j for j, exp in enumerate(EXPECTED_INPUT_SHAPES) if j not in used and find_perm(exp, actual) is not None]
        if len(cands) == 1:
            in_roles[i] = cands[0]
            used.add(cands[0])
        else:
            rem = [j for j in range(len(EXPECTED_INPUT_SHAPES)) if j not in used]
            if rem:
                in_roles[i] = rem[0]
                used.add(rem[0])
    in_spec = []
    for i, d in enumerate(in_d):
        role = in_roles[i]
        if role is None:
            errs.append(f"unmapped input {d['name']}")
            continue
        exp = EXPECTED_INPUT_SHAPES[role]
        actual = tuple(int(x) for x in d["shape"])
        p = find_perm(exp, actual)
        if p is None:
            errs.append(f"input {d['name']} actual {actual} not permutation of expected {exp}")
            continue
        in_spec.append({"detail_index": i, "role": role, "perm": p, "expected": exp, "actual": actual, "name": d["name"]})
    out_roles = [None] * len(out_d)
    if len(out_d) == len(EXPECTED_OUTPUT_SHAPES):
        used_o = set()
        for i, d in enumerate(out_d):
            nm = d["name"].split(":")[0].lower()
            if "vocals_stft" in nm:
                out_roles[i] = 0
                used_o.add(0)
            elif "vocal_prob" in nm:
                out_roles[i] = 1
                used_o.add(1)
            else:
                for j, s in enumerate(STATE_NAMES, start=2):
                    if s in nm and j not in used_o:
                        out_roles[i] = j
                        used_o.add(j)
                        break
        if any(v is None for v in out_roles):
            out_roles = list(range(len(EXPECTED_OUTPUT_SHAPES)))
    else:
        errs.append(f"unexpected output count {len(out_d)} vs {len(EXPECTED_OUTPUT_SHAPES)}")
    out_spec = []
    for i, d in enumerate(out_d):
        role = out_roles[i]
        exp = EXPECTED_OUTPUT_SHAPES[role]
        actual = tuple(int(x) for x in d["shape"])
        p = find_perm(exp, actual)
        if p is None:
            errs.append(f"output {d['name']} actual {actual} not permutation of expected {exp}")
            continue
        out_spec.append({"detail_index": i, "role": role, "perm_inv": inverse_perm(p), "expected": exp, "actual": actual, "name": d["name"]})
    return in_spec, out_spec, errs


def quantize_for_input(arr: np.ndarray, detail: dict) -> np.ndarray:
    dtype = detail["dtype"]
    if dtype in (np.int8, np.uint8):
        qp = detail["quantization_parameters"]
        scale = np.float32(qp["scales"][0])
        zp = np.int32(qp["zero_points"][0])
        lo, hi = (-128, 127) if dtype == np.int8 else (0, 255)
        return np.clip(np.round(arr / scale) + zp, lo, hi).astype(dtype)
    return np.ascontiguousarray(arr, dtype=np.float32)


def dequantize_output(raw: np.ndarray, detail: dict) -> np.ndarray:
    dtype = detail["dtype"]
    if dtype in (np.int8, np.uint8):
        qp = detail["quantization_parameters"]
        return (raw.astype(np.float32) - np.float32(qp["zero_points"][0])) * np.float32(qp["scales"][0])
    return raw.astype(np.float32)


def run_tflite(interp, in_spec, out_spec, chunks):
    in_d = interp.get_input_details()
    out_d = interp.get_output_details()
    state = [np.zeros(sh, dtype=np.float32) for sh in STATE_SHAPES]
    results = []
    for ch in chunks:
        for spec in in_spec:
            role = spec["role"]
            arr = ch if role == 0 else state[role - 1]
            x = np.ascontiguousarray(np.transpose(arr, spec["perm"]), dtype=np.float32)
            d = in_d[spec["detail_index"]]
            interp.set_tensor(d["index"], np.ascontiguousarray(quantize_for_input(x, d)))
        interp.invoke()
        out_float = [None] * len(EXPECTED_OUTPUT_SHAPES)
        for spec in out_spec:
            d = out_d[spec["detail_index"]]
            raw = interp.get_tensor(d["index"])
            tr = np.ascontiguousarray(np.transpose(dequantize_output(raw, d), spec["perm_inv"]), dtype=np.float32)
            if tuple(tr.shape) != spec["expected"]:
                raise RuntimeError(f"output role {spec['role']} shape {tr.shape} != {spec['expected']}")
            out_float[spec["role"]] = tr
        state = [np.array(out_float[2 + j], copy=True) for j in range(len(STATE_NAMES))]
        results.append({"vocals_stft": np.array(out_float[0], copy=True), "vocal_prob": np.array(out_float[1], copy=True)})
    return results, state


def run_torch(wrapper, chunks, torch):
    state = [torch.zeros(sh, dtype=torch.float32) for sh in STATE_SHAPES]
    results = []
    with torch.no_grad():
        for ch in chunks:
            out = wrapper(torch.from_numpy(ch), *state)
            state = [o.detach().clone() for o in out[2:]]
            results.append({"vocals_stft": out[0].detach().cpu().numpy(), "vocal_prob": out[1].detach().cpu().numpy()})
    return results, [s.detach().cpu().numpy() for s in state]


def collect_calib_samples(wrapper, chunks, torch, capture_indices):
    state = [torch.zeros(sh, dtype=torch.float32) for sh in STATE_SHAPES]
    samples = {}
    with torch.no_grad():
        for ci, ch in enumerate(chunks):
            if ci in capture_indices:
                sample = {"args_0": np.array(ch, dtype=np.float32, copy=True)}
                for k in range(len(STATE_NAMES)):
                    sample[f"args_{k + 1}"] = state[k].detach().cpu().numpy().astype(np.float32, copy=True)
                samples[ci] = sample
            out = wrapper(torch.from_numpy(ch), *state)
            state = [o.detach().clone() for o in out[2:]]
    return samples


def compare(ref_results, test_results, ref_states, test_states):
    def agg(key):
        e = r = mx = 0.0
        n = 0
        for a, b in zip(ref_results, test_results):
            x = a[key].astype(np.float64)
            y = b[key].astype(np.float64)
            d = y - x
            e += float(np.sum(d * d))
            r += float(np.sum(x * x))
            mx = max(mx, float(np.max(np.abs(d))) if d.size else 0.0)
            n += x.size
        er = float(np.sqrt(e / max(1, n)))
        return {"snr_db": float(10.0 * np.log10(max(r, 1e-30) / max(e, 1e-30))), "max_abs": mx, "err_rms": er, "err_rms_dbfs": float(20.0 * np.log10(max(er, 1e-12))), "ref_max": max(float(np.max(np.abs(a[key]))) for a in ref_results)}
    out = {"vocals_stft": agg("vocals_stft"), "vocal_prob": agg("vocal_prob")}
    out["final_state_max_abs"] = {nm: float(np.max(np.abs(r.astype(np.float64) - t.astype(np.float64)))) for nm, r, t in zip(STATE_NAMES, ref_states, test_states)}
    return out


def evaluate_model(label, path, refs, songs, stft_np):
    entry = {"file": path.name, "bytes": path.stat().st_size, "mib": round(path.stat().st_size / (1024 * 1024), 3), "sha256": sha256_file(path)}
    try:
        interp = make_interpreter(path, 2)
    except Exception as err:
        entry["error"] = repr(err)
        return entry
    entry["io"] = {
        "inputs": [(d["name"], tuple(int(x) for x in d["shape"]), str(d["dtype"])) for d in interp.get_input_details()],
        "outputs": [(d["name"], tuple(int(x) for x in d["shape"]), str(d["dtype"])) for d in interp.get_output_details()],
    }
    in_spec, out_spec, errs = match_io(interp)
    entry["mapping"] = {"inputs": in_spec, "outputs": out_spec, "errors": errs}
    if errs:
        entry["error"] = f"io mapping errors: {errs}"
        return entry
    for name, (ref_res, ref_state) in refs.items():
        chunks = [stft_np] if name == "synthetic" else songs[name]
        res, state = run_tflite(interp, in_spec, out_spec, chunks)
        entry[f"parity_{name}"] = compare(ref_res, res, ref_state, state)
    entry["bench_x86"] = [benchmark_tflite(path, threads=t, warmup=4, iters=16) for t in BENCH_THREADS]
    return entry


def benchmark_tflite(path, threads, warmup=4, iters=16):
    interp = make_interpreter(path, threads)
    in_spec, out_spec, errs = match_io(interp)
    if errs:
        raise RuntimeError(f"io mapping errors: {errs}")
    in_d = interp.get_input_details()
    syn = synth_stft()
    zeros_by_role = {r: np.zeros(EXPECTED_INPUT_SHAPES[r], dtype=np.float32) for r in range(1, len(EXPECTED_INPUT_SHAPES))}
    def feed():
        for spec in in_spec:
            arr = syn if spec["role"] == 0 else zeros_by_role[spec["role"]]
            x = np.ascontiguousarray(np.transpose(arr, spec["perm"]), dtype=np.float32)
            d = in_d[spec["detail_index"]]
            interp.set_tensor(d["index"], np.ascontiguousarray(quantize_for_input(x, d)))
    for _ in range(warmup):
        feed()
        interp.invoke()
    ts = []
    for _ in range(iters):
        feed()
        t0 = time.perf_counter()
        interp.invoke()
        ts.append((time.perf_counter() - t0) * 1000.0)
    ts.sort()
    return {"threads": threads, "warmup": warmup, "iters": iters, "mean_ms": round(statistics.mean(ts), 2), "p50_ms": round(ts[len(ts) // 2], 2), "p95_ms": round(ts[int(len(ts) * 0.95) - 1], 2), "min_ms": round(min(ts), 2)}


def save_parity_chunks(path, chunks):
    with path.open("wb") as f:
        f.write(np.array([len(chunks)], dtype="<i4").tobytes())
        for c in chunks:
            f.write(np.asarray(c, dtype="<f4").tobytes())
    return {"file": path.name, "chunks": len(chunks), "bytes": path.stat().st_size, "sha256": sha256_file(path), "source": "spleeter_audio_example.mp3 tail 2.0s, first 16 chunks, zero initial state"}


def save_e2e_pcm(path, audio_path, tail_seconds=2.0):
    import soundfile as sf
    data, sr = sf.read(str(audio_path), dtype="float32", always_2d=True)
    if sr != 44100 or data.shape[1] < 2:
        raise ValueError(f"{audio_path}: expected 44.1 kHz stereo, got {sr} Hz / {data.shape[1]} ch")
    tail = np.ascontiguousarray(data[-int(tail_seconds * sr):, :2], dtype=np.float32)
    tail.astype("<f4").tofile(path)
    return {"file": path.name, "frames": int(tail.shape[0]), "sample_rate": 44100, "channels": 2, "bytes": path.stat().st_size, "sha256": sha256_file(path), "source": "spleeter_audio_example.mp3 tail 2.0s, raw float32 interleaved stereo PCM", "chunk_frames": 2048, "full_chunks": int(tail.shape[0] // 2048)}


def model_meta(path, seconds):
    return {"file": path.name, "bytes": path.stat().st_size, "mib": round(path.stat().st_size / (1024 * 1024), 2), "sha256": sha256_file(path), "seconds": round(seconds, 2)}


def write_report_md(path, report):
    out = ["# StarryStream v1 LiteRT/TFLite POC", ""]
    out.append(f"- Env: Python {report['env']['python']}, torch {report['env']['torch']}, litert-torch {report['env']['litert_torch']}, ai-edge-litert {report['env']['ai_edge_litert']}, numpy {report['env']['numpy']}")
    out.append(f"- Checkpoint: {report['pinned']['starry_commit']}, sha256 match={report['pinned']['sha_match']}")
    out.append(f"- FP32 conversion: {report['convert']['seconds']:.1f} s, {report['convert']['file_mib']:.2f} MiB")
    if "calibration" in report:
        out.append(f"- Static calibration: {report['calibration']['seconds']:.1f} s, samples={report['calibration']['samples']}, update={report['calibration']['update']}")
    for label, entry in report["models"].items():
        out.append("")
        out.append(f"## {label}")
        out.append(f"- size {entry.get('mib', 0):.2f} MiB; sha256 {entry.get('sha256', 'n/a')}")
        if "error" in entry:
            out.append(f"- ERROR: {entry['error']}")
            continue
        for key, val in entry.items():
            if key.startswith("parity_"):
                out.append(f"- {key}: vocals_stft SNR {val['vocals_stft']['snr_db']:.1f} dB, err_rms {val['vocals_stft']['err_rms']:.2e}, max_abs {val['vocals_stft']['max_abs']:.3e}; vocal_prob SNR {val['vocal_prob']['snr_db']:.1f} dB")
        for b in entry.get("bench_x86", []):
            out.append(f"- x86 t{b['threads']}: mean {b['mean_ms']} ms, p50 {b['p50_ms']} ms, p95 {b['p95_ms']} ms (warmup {b['warmup']}, iters {b['iters']})")
    if "parity_chunks" in report:
        out.append("")
        out.append(f"- APK parity chunks: {report['parity_chunks']['file']} ({report['parity_chunks']['chunks']} chunks, {report['parity_chunks']['bytes']} bytes, sha256 {report['parity_chunks']['sha256']})")
    if "e2e_pcm" in report:
        out.append(f"- APK e2e PCM: {report['e2e_pcm']['file']} ({report['e2e_pcm']['frames']} frames, 44.1 kHz stereo, {report['e2e_pcm']['full_chunks']} full 2048-frame chunks, sha256 {report['e2e_pcm']['sha256']})")
    out.append("\nNote: x86 timings are CI-host reference only; real device timings come from the TFLite benchmark APK.")
    path.write_text("\n".join(out) + "\n", encoding="utf-8")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--starry-dir", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    ap.add_argument("--audio-dir", type=Path, default=None)
    args = ap.parse_args()
    starry_dir = args.starry_dir.resolve()
    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    sys.path.insert(0, str(starry_dir))
    import torch
    try:
        import litert_torch
    except ImportError:
        import ai_edge_torch as litert_torch
    import ai_edge_litert
    model_src = starry_dir / "starry_stream" / "model.py"
    source_text = model_src.read_text(encoding="utf-8")
    patched_count = source_text.count("h.amax(dim=2)")
    if patched_count:
        model_src.write_text(source_text.replace("h.amax(dim=2)", "torch.max(h, dim=2).values"), encoding="utf-8")
    print(f"patched h.amax occurrences: {patched_count}", flush=True)
    from starry_stream.model import count_parameters, load_checkpoint
    cpk = starry_dir / "models/starry-stream-v1.pt"
    cpk_sha = sha256_file(cpk)
    report = {
        "env": {"python": platform.python_version(), "platform": platform.platform(), "torch": torch.__version__, "litert_torch": getattr(litert_torch, "__version__", "unknown"), "ai_edge_litert": getattr(ai_edge_litert, "__version__", "unknown"), "numpy": np.__version__},
        "pinned": {"starry_commit": __import__("subprocess").check_output(["git", "-C", str(starry_dir), "rev-parse", "HEAD"], text=True).strip(), "checkpoint_sha256": cpk_sha, "expected": EXPECTED_CPK_SHA256, "sha_match": cpk_sha == EXPECTED_CPK_SHA256},
    }
    print("env:", json.dumps(report["env"]), flush=True)
    if cpk_sha != EXPECTED_CPK_SHA256:
        print("checkpoint hash mismatch", file=sys.stderr)
        return 2
    model = load_checkpoint(cpk, map_location="cpu")
    report["model"] = {"params": count_parameters(model)}
    import torch.nn as nn

    class Wrapper(nn.Module):
        def __init__(self, inner):
            super().__init__()
            self.inner = inner
        def forward(self, stft, state_in_delay, state_s1, state_s2, state_s3, state_bn_conv, state_bn_gru, state_la_k, state_la_v, state_la_valid):
            return self.inner.forward_streaming_step(stft, state_in_delay, state_s1, state_s2, state_s3, state_bn_conv, state_bn_gru, state_la_k, state_la_v, state_la_valid, unroll_gru=True)

    wrapper = Wrapper(model).eval()
    state0 = model.init_streaming_state(batch_size=1, device="cpu", dtype=torch.float32)
    stft_np = synth_stft()
    sample_inputs = (torch.from_numpy(stft_np), *(state0[nm].clone() for nm in STATE_NAMES))
    try:
        print("converting with litert_torch...", flush=True)
        t0 = time.perf_counter()
        edge_model = litert_torch.convert(wrapper, sample_inputs)
        conv_s = time.perf_counter() - t0
        tflite_path = out_dir / "starry-stream-v1-fp32.tflite"
        edge_model.export(str(tflite_path))
        report["convert"] = {"ok": True, "seconds": conv_s, "file_bytes": tflite_path.stat().st_size, "file_mib": tflite_path.stat().st_size / (1024 * 1024), "sha256": sha256_file(tflite_path)}
        print("converted:", json.dumps(report["convert"]), flush=True)
    except Exception as err:
        report["convert"] = {"ok": False, "error": repr(err), "trace": traceback.format_exc()}
        print("CONVERT FAILED:", repr(err), flush=True)
        traceback.print_exc()
        (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        return 3
    refs = {}
    songs = {}
    if args.audio_dir and args.audio_dir.is_dir():
        for name, fname in (("spleeter_example", "spleeter_audio_example.mp3"), ("demucs_test", "demucs_test.mp3")):
            p = args.audio_dir / fname
            if p.is_file():
                songs[name] = load_audio_chunks(p, tail_seconds=2.0)
    refs["synthetic"] = run_torch(wrapper, [stft_np], torch)
    for name, chunks in songs.items():
        refs[name] = run_torch(wrapper, chunks, torch)
        print(f"torch ref {name}: {len(chunks)} chunks", flush=True)
    report["models"] = {}
    report["models"]["fp32"] = evaluate_model("fp32", tflite_path, refs, songs, stft_np)
    print("fp32 parity done:", json.dumps({k: v for k, v in report["models"]["fp32"].items() if k.startswith("parity_")}, indent=2), flush=True)
    parity_chunks = (songs.get("spleeter_example") or [stft_np])[:PARITY_CHUNK_COUNT]
    report["parity_chunks"] = save_parity_chunks(out_dir / "parity_chunks_fp32.bin", parity_chunks)
    e2e_src = args.audio_dir / "spleeter_audio_example.mp3" if args.audio_dir else None
    if e2e_src is not None and e2e_src.is_file():
        report["e2e_pcm"] = save_e2e_pcm(out_dir / "e2e_pcm_spleeter_tail2s.f32", e2e_src)
        print("e2e pcm:", json.dumps(report["e2e_pcm"]), flush=True)
    all_chunks = [stft_np] + [c for chunks in songs.values() for c in chunks]
    calib_indices = {0}
    if "spleeter_example" in songs:
        n1 = len(songs["spleeter_example"])
        calib_indices.update({min(9, n1), n1})
        if "demucs_test" in songs:
            n2 = len(songs["demucs_test"])
            calib_indices.update({1 + n1 + min(8, n2 - 1), 1 + n1 + n2 - 1})
    print("calibration indices:", sorted(calib_indices), flush=True)
    calib_samples = collect_calib_samples(wrapper, all_chunks, torch, calib_indices)
    from ai_edge_quantizer import Quantizer, algorithm_manager, calibrator, qtyping, recipe, recipe_manager
    from ai_edge_quantizer.utils import calibration_utils
    try:
        t0 = time.perf_counter()
        q_dyn = Quantizer(str(tflite_path), recipe.dynamic_wi8_afp32())
        res_dyn = q_dyn.quantize()
        dyn_path = out_dir / "starry-stream-v1-fp32_dynamic_int8.tflite"
        res_dyn.export_model(dyn_path, overwrite=True)
        report.setdefault("quantization", {})["dynamic_int8"] = model_meta(dyn_path, time.perf_counter() - t0)
        report["models"]["dynamic_int8"] = evaluate_model("dynamic_int8", dyn_path, refs, songs, stft_np)
        print("dynamic_int8 done", flush=True)
        del q_dyn, res_dyn
        selective = (("dyn_bottleneck_int8", ".*HybridStreamingDualPathBlock.*"), ("dyn_ffn_int8", ".*SwiGLU.*FFN.*"), ("dyn_attn_int8", ".*StaticRoPECrossBa.*"))
        report["selective_patterns"] = {name: pat for name, pat in selective}
        for label, pat in selective:
            rm_sel = recipe_manager.RecipeManager()
            for op_name in (qtyping.TFLOperationName.CONV_2D, qtyping.TFLOperationName.DEPTHWISE_CONV_2D):
                rm_sel.add_dynamic_config(regex=pat, operation_name=op_name, num_bits=8, granularity=qtyping.QuantGranularity.CHANNELWISE, algorithm_key=algorithm_manager.AlgorithmName.MIN_MAX_UNIFORM_QUANT)
            q_sel = Quantizer(str(tflite_path), rm_sel.get_quantization_recipe())
            t0 = time.perf_counter()
            res_sel = q_sel.quantize()
            sel_path = out_dir / f"starry-stream-v1-fp32_{label}.tflite"
            res_sel.export_model(sel_path, overwrite=True)
            report["quantization"][label] = model_meta(sel_path, time.perf_counter() - t0)
            report["models"][label] = evaluate_model(label, sel_path, refs, songs, stft_np)
            print(f"{label} done", flush=True)
            del q_sel, res_sel
        q_static = Quantizer(str(tflite_path), recipe.static_wi8_ai8())
        rm = recipe_manager.RecipeManager()
        rm.load_quantization_recipe(q_static.get_quantization_recipe())
        cal = calibrator.Calibrator(str(tflite_path), num_threads=2, qsv_update_func=calibration_utils.min_max_update)
        t0 = time.perf_counter()
        cal.calibrate({"serving_default": [calib_samples[i] for i in sorted(calib_samples)]}, rm)
        calib_s = time.perf_counter() - t0
        qsv = cal.get_model_qsvs()
        report["calibration"] = {"seconds": calib_s, "samples": sorted(calib_samples), "tensors": len(qsv), "update": "min_max", "num_threads": 2}
        print(f"calibrated {len(qsv)} tensors in {calib_s:.1f}s", flush=True)
        del cal
        t0 = time.perf_counter()
        res_static = q_static.quantize(calibration_result=qsv)
        static_path = out_dir / "starry-stream-v1-fp32_static_int8.tflite"
        res_static.export_model(static_path, overwrite=True)
        report["quantization"]["static_int8"] = model_meta(static_path, time.perf_counter() - t0)
        report["models"]["static_int8"] = evaluate_model("static_int8", static_path, refs, songs, stft_np)
        print("static_int8 done", flush=True)
        del res_static
        rm_conv = recipe_manager.RecipeManager()
        for op_name in (qtyping.TFLOperationName.CONV_2D, qtyping.TFLOperationName.DEPTHWISE_CONV_2D):
            rm_conv.add_static_config(regex=".*", operation_name=op_name, activation_num_bits=8, weight_num_bits=8, algorithm_key=algorithm_manager.AlgorithmName.MIN_MAX_UNIFORM_QUANT)
        q_conv = Quantizer(str(tflite_path), rm_conv.get_quantization_recipe())
        t0 = time.perf_counter()
        res_conv = q_conv.quantize(calibration_result=qsv)
        conv_path = out_dir / "starry-stream-v1-fp32_conv_int8.tflite"
        res_conv.export_model(conv_path, overwrite=True)
        report["quantization"]["conv_int8"] = model_meta(conv_path, time.perf_counter() - t0)
        report["models"]["conv_int8"] = evaluate_model("conv_int8", conv_path, refs, songs, stft_np)
        print("conv_int8 done", flush=True)
    except Exception as err:
        report["quantization_error"] = repr(err)
        report["quantization_trace"] = traceback.format_exc()
        print("QUANTIZATION FAILED:", repr(err), flush=True)
        traceback.print_exc()
    (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    write_report_md(out_dir / "report.md", report)
    print("== REPORT ==", flush=True)
    print((out_dir / "report.md").read_text(encoding="utf-8"), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
