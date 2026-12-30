#!/usr/bin/env python3
"""StarryStream v1 POC: export explicit-state ONNX, verify parity, quantize, benchmark."""
from __future__ import annotations

import argparse
import gc
import hashlib
import json
import os
import platform
import subprocess
import sys
import time
import traceback
from collections import Counter
from pathlib import Path

import numpy as np

SR = 44100
NFFT = 4096
HOP = 1024
CHUNK_FRAMES = 2
CHUNK_SAMPLES = CHUNK_FRAMES * HOP
LOOKAHEAD_FRAMES = 3
MODEL_DELAY = (NFFT - HOP) + LOOKAHEAD_FRAMES * HOP  # 6144
STATE_NAMES = ("in_delay", "s1", "s2", "s3", "bn_conv", "bn_gru", "la_k", "la_v", "la_valid")
EXPECTED_CPK_SHA256 = "c02853ad16d929073114a53f604706ac026f42037acb8d623bfad4ed222e247b"
CHUNK_MS = CHUNK_SAMPLES * 1000.0 / SR


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def synth_mix(seconds: float = 2.0, seed: int = 20261230, variant: int = 0) -> np.ndarray:
    """Deterministic stereo 44.1 kHz signal (not music; only for parity/timing/calibration)."""
    n = int(SR * seconds)
    rng = np.random.default_rng(seed)
    t = np.arange(n, dtype=np.float64) / SR
    if variant == 0:
        env = 0.45 + 0.55 * np.sin(2.0 * np.pi * 0.19 * t) ** 2
        left = (0.24 * np.sin(2.0 * np.pi * 220.0 * t)
                + 0.18 * np.sin(2.0 * np.pi * 440.0 * t + 0.3)
                + 0.12 * np.sin(2.0 * np.pi * 880.0 * t + 0.7)
                + 0.08 * np.sin(2.0 * np.pi * 1760.0 * t + 0.2))
        right = (0.24 * np.sin(2.0 * np.pi * 196.0 * t + 0.5)
                 + 0.18 * np.sin(2.0 * np.pi * 392.0 * t + 0.1)
                 + 0.12 * np.sin(2.0 * np.pi * 784.0 * t + 0.4)
                 + 0.08 * np.sin(2.0 * np.pi * 1568.0 * t + 1.0))
    else:
        # Held-out calibration variant: vibrato harmonic stack + chirp + broadband noise.
        env = 0.35 + 0.65 * np.abs(np.sin(2.0 * np.pi * 0.11 * t))
        f0 = 180.0 + 40.0 * np.sin(2.0 * np.pi * 0.07 * t)
        phase = 2.0 * np.pi * np.cumsum(f0) / SR
        left = (0.22 * np.sin(phase) + 0.16 * np.sin(2.0 * phase + 0.2)
                + 0.10 * np.sin(3.0 * phase + 0.5) + 0.08 * np.sin(2.0 * np.pi * 3000.0 * t))
        right = (0.22 * np.sin(phase * 1.03 + 0.4) + 0.16 * np.sin(2.0 * phase * 1.03 + 0.7)
                 + 0.10 * np.sin(3.0 * phase * 1.03 + 0.1) + 0.08 * np.sin(2.0 * np.pi * 2700.0 * t + 0.3))
    left += 0.04 * rng.standard_normal(n)
    right += 0.04 * rng.standard_normal(n)
    mix = np.stack([left * env, right * env]).astype(np.float32)
    peak = float(np.max(np.abs(mix)))
    if peak > 0:
        mix *= 0.55 / peak
    return mix


def prepare_stream(mix: np.ndarray):
    n = mix.shape[1]
    need = n + MODEL_DELAY
    pad_rem = (CHUNK_SAMPLES - (need % CHUNK_SAMPLES)) % CHUNK_SAMPLES
    mix_ext = np.pad(mix, ((0, 0), (0, MODEL_DELAY + pad_rem)), mode="constant").astype(np.float32)
    return n, mix_ext


def load_starry(starry_dir: Path):
    sys.path.insert(0, str(starry_dir))
    from starry_stream.blocks import StreamingSTFTProcessor
    from starry_stream.model import count_parameters, load_checkpoint
    return StreamingSTFTProcessor, count_parameters, load_checkpoint


def snr_db(ref: np.ndarray, test: np.ndarray) -> float:
    err = test.astype(np.float64) - ref.astype(np.float64)
    denom = float(np.sum(err * err))
    if denom == 0.0:
        return float("inf")
    num = float(np.sum(ref.astype(np.float64) ** 2))
    return 10.0 * np.log10(max(num, 1e-30) / denom)


def diff_metrics(ref: np.ndarray, test: np.ndarray) -> dict:
    diff = np.abs(ref.astype(np.float64) - test.astype(np.float64))
    err = test.astype(np.float64) - ref.astype(np.float64)
    ref_rms = float(np.sqrt(np.mean(ref.astype(np.float64) ** 2))) if ref.size else 0.0
    err_rms = float(np.sqrt(np.mean(err ** 2))) if err.size else 0.0
    return {
        "max_abs": float(np.max(diff)) if diff.size else 0.0,
        "mean_abs": float(np.mean(diff)) if diff.size else 0.0,
        "snr_db": snr_db(ref, test),
        "ref_rms": ref_rms,
        "err_rms": err_rms,
        "err_rms_dbfs": float(20.0 * np.log10(max(err_rms, 1e-12))),
    }


def stats_ms(values: list[float]) -> dict:
    arr = np.array(values, dtype=np.float64)
    if arr.size == 0:
        return {}
    p95 = float(np.percentile(arr, 95))
    p99 = float(np.percentile(arr, 99))
    return {
        "count": int(arr.size),
        "mean_ms": float(np.mean(arr)),
        "p50_ms": float(np.percentile(arr, 50)),
        "p95_ms": p95,
        "p99_ms": p99,
        "min_ms": float(np.min(arr)),
        "max_ms": float(np.max(arr)),
        "rt_factor_p95": float(CHUNK_MS / p95) if p95 > 0 else None,
    }


def run_pytorch_reference(model, mix_ext: np.ndarray, torch, StreamingSTFTProcessor, unroll_gru: bool):
    proc = StreamingSTFTProcessor(device="cpu")
    state = model.init_streaming_state(batch_size=1, device="cpu", dtype=torch.float32)
    state_list = [state[nm] for nm in STATE_NAMES]
    chunks = []
    step_ms = []
    with torch.inference_mode():
        for pos in range(0, mix_ext.shape[1], CHUNK_SAMPLES):
            wav = torch.from_numpy(mix_ext[:, pos:pos + CHUNK_SAMPLES][None, :, :])
            stft_in = proc.analysis(wav)
            t0 = time.perf_counter()
            out = model.forward_streaming_step(stft_in, *state_list, unroll_gru=unroll_gru)
            step_ms.append((time.perf_counter() - t0) * 1000.0)
            state_list = list(out[2:])
            chunks.append(proc.synthesis(out[0].float())[0].numpy())
    return np.concatenate(chunks, axis=-1), step_ms


def run_parity_lockstep(model, session, mix_ext: np.ndarray, torch, StreamingSTFTProcessor, out_names):
    """PyTorch unroll vs ONNX FP32 on identical chunks; returns waveforms + per-chunk diffs."""
    proc = StreamingSTFTProcessor(device="cpu")
    proc_onnx_synth = StreamingSTFTProcessor(device="cpu")
    py_state = model.init_streaming_state(batch_size=1, device="cpu", dtype=torch.float32)
    py_list = [py_state[nm] for nm in STATE_NAMES]
    inputs = {i.name: i for i in session.get_inputs()}
    onnx_state = {nm: np.zeros(tuple(inputs[f"state_{nm}"].shape), dtype=np.float32) for nm in STATE_NAMES}
    py_chunks = []
    onnx_chunks = []
    py_step_ms = []
    onnx_step_ms = []
    max_stft = 0.0
    max_prob = 0.0
    max_state = {nm: 0.0 for nm in STATE_NAMES}
    with torch.inference_mode():
        for pos in range(0, mix_ext.shape[1], CHUNK_SAMPLES):
            wav = torch.from_numpy(mix_ext[:, pos:pos + CHUNK_SAMPLES][None, :, :])
            stft_in = proc.analysis(wav)
            stft_np = np.ascontiguousarray(stft_in.numpy(), dtype=np.float32)
            t0 = time.perf_counter()
            py_out = model.forward_streaming_step(stft_in, *py_list, unroll_gru=True)
            py_step_ms.append((time.perf_counter() - t0) * 1000.0)
            py_list = list(py_out[2:])
            feeds = {"stft": stft_np}
            feeds.update({f"state_{nm}": onnx_state[nm] for nm in STATE_NAMES})
            t0 = time.perf_counter()
            o = session.run(out_names, feeds)
            onnx_step_ms.append((time.perf_counter() - t0) * 1000.0)
            onnx_state = {nm: np.ascontiguousarray(o[2 + i], dtype=np.float32) for i, nm in enumerate(STATE_NAMES)}
            max_stft = max(max_stft, float(np.max(np.abs(py_out[0].numpy() - o[0]))))
            max_prob = max(max_prob, float(np.max(np.abs(py_out[1].numpy() - o[1]))))
            for i, nm in enumerate(STATE_NAMES):
                max_state[nm] = max(max_state[nm], float(np.max(np.abs(py_out[2 + i].numpy() - o[2 + i]))))
            py_chunks.append(proc.synthesis(py_out[0].float())[0].numpy())
            onnx_chunks.append(proc_onnx_synth.synthesis(torch.from_numpy(np.ascontiguousarray(o[0])))[0].numpy())
    return {
        "py_wave": np.concatenate(py_chunks, axis=-1),
        "onnx_wave": np.concatenate(onnx_chunks, axis=-1),
        "py_step_ms": py_step_ms,
        "onnx_step_ms": onnx_step_ms,
        "chunk_stft_max_abs": max_stft,
        "chunk_vocal_prob_max_abs": max_prob,
        "state_max_abs": max_state,
    }


def run_onnx_wave(session, mix_ext: np.ndarray, torch, StreamingSTFTProcessor, out_names):
    proc = StreamingSTFTProcessor(device="cpu")
    inputs = {i.name: i for i in session.get_inputs()}
    state = {nm: np.zeros(tuple(inputs[f"state_{nm}"].shape), dtype=np.float32) for nm in STATE_NAMES}
    chunks = []
    step_ms = []
    for pos in range(0, mix_ext.shape[1], CHUNK_SAMPLES):
        wav = torch.from_numpy(mix_ext[:, pos:pos + CHUNK_SAMPLES][None, :, :])
        stft_np = np.ascontiguousarray(proc.analysis(wav).numpy(), dtype=np.float32)
        feeds = {"stft": stft_np}
        feeds.update({f"state_{nm}": state[nm] for nm in STATE_NAMES})
        t0 = time.perf_counter()
        o = session.run(out_names, feeds)
        step_ms.append((time.perf_counter() - t0) * 1000.0)
        state = {nm: np.ascontiguousarray(o[2 + i], dtype=np.float32) for i, nm in enumerate(STATE_NAMES)}
        chunks.append(proc.synthesis(torch.from_numpy(np.ascontiguousarray(o[0])))[0].numpy())
    return np.concatenate(chunks, axis=-1), step_ms


def make_session(path: Path, threads: int, provider: str | None = None):
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.inter_op_num_threads = 1
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    providers = [provider, "CPUExecutionProvider"] if provider else ["CPUExecutionProvider"]
    return ort.InferenceSession(str(path), sess_options=so, providers=providers)


def benchmark_onnx(path: Path, chunks: list[np.ndarray], out_names, threads: int, max_chunks: int = 24, max_seconds: float = 20.0, provider: str | None = None):
    session = make_session(path, threads, provider=provider)
    inputs = {i.name: i for i in session.get_inputs()}
    state = {nm: np.zeros(tuple(inputs[f"state_{nm}"].shape), dtype=np.float32) for nm in STATE_NAMES}
    def step(chunk: np.ndarray) -> None:
        nonlocal state
        feeds = {"stft": chunk}
        feeds.update({f"state_{nm}": state[nm] for nm in STATE_NAMES})
        outs = session.run(out_names, feeds)
        state = {nm: np.ascontiguousarray(outs[2 + i], dtype=np.float32) for i, nm in enumerate(STATE_NAMES)}
    for i in range(min(4, len(chunks))):
        step(chunks[i])
    times = []
    start = time.perf_counter()
    for i in range(max_chunks):
        t0 = time.perf_counter()
        step(chunks[i % len(chunks)])
        times.append((time.perf_counter() - t0) * 1000.0)
        if (time.perf_counter() - start) > max_seconds:
            break
    session = None
    gc.collect()
    return stats_ms(times)


def benchmark_torch(model, chunks: list[np.ndarray], torch, threads: int, unroll_gru: bool, max_chunks: int = 24, max_seconds: float = 20.0):
    torch.set_num_threads(threads)
    state = model.init_streaming_state(batch_size=1, device="cpu", dtype=torch.float32)
    state_list = [state[nm] for nm in STATE_NAMES]
    def step(chunk: np.ndarray) -> None:
        nonlocal state_list
        out = model.forward_streaming_step(torch.from_numpy(chunk), *state_list, unroll_gru=unroll_gru)
        state_list = list(out[2:])
    with torch.inference_mode():
        for i in range(min(3, len(chunks))):
            step(chunks[i])
        times = []
        start = time.perf_counter()
        for i in range(max_chunks):
            t0 = time.perf_counter()
            step(chunks[i % len(chunks)])
            times.append((time.perf_counter() - t0) * 1000.0)
            if (time.perf_counter() - start) > max_seconds:
                break
    gc.collect()
    return stats_ms(times)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--starry-dir", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    ap.add_argument("--audio-dir", type=Path, default=None)
    args = ap.parse_args()
    starry_dir = args.starry_dir.resolve()
    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    import torch
    import onnx
    import onnxruntime as ort

    StreamingSTFTProcessor, count_parameters, load_checkpoint = load_starry(starry_dir)
    report: dict = {
        "env": {
            "python": platform.python_version(),
            "platform": platform.platform(),
            "torch": torch.__version__,
            "onnx": onnx.__version__,
            "onnxruntime": ort.__version__,
            "ort_providers": list(ort.get_available_providers()),
            "numpy": np.__version__,
            "cpu_count": os.cpu_count(),
            "cpu_model": next((ln.split(":", 1)[1].strip() for ln in open("/proc/cpuinfo", encoding="utf-8", errors="ignore") if ln.startswith("model name")), platform.processor()),
            "note": "GitHub Actions x86_64 runner, NOT an Android device; timings are only a rough upper bound.",
        },
        "pinned": {
            "starry_stream_commit": subprocess.check_output(["git", "-C", str(starry_dir), "rev-parse", "HEAD"], text=True).strip(),
            "checkpoint": "models/starry-stream-v1.pt",
            "expected_sha256": EXPECTED_CPK_SHA256,
        },
        "chunk_ms": CHUNK_MS,
        "model_delay_samples": MODEL_DELAY,
    }

    cpk = starry_dir / "models/starry-stream-v1.pt"
    cpk_sha = sha256_file(cpk)
    report["pinned"]["actual_sha256"] = cpk_sha
    report["pinned"]["sha_match"] = cpk_sha == EXPECTED_CPK_SHA256
    print(f"checkpoint sha256={cpk_sha} match={cpk_sha == EXPECTED_CPK_SHA256}", flush=True)
    if cpk_sha != EXPECTED_CPK_SHA256:
        print("checkpoint hash mismatch; refusing to continue", file=sys.stderr)
        return 2

    model = load_checkpoint(cpk, map_location="cpu")
    report["model"] = {"params": count_parameters(model), "fp32_checkpoint_bytes": cpk.stat().st_size}
    print("params:", report["model"]["params"], flush=True)

    import torch.nn as nn
    class OnnxExplicitStateWrapper(nn.Module):
        def __init__(self, inner):
            super().__init__()
            self.inner = inner
        def forward(self, stft, state_in_delay, state_s1, state_s2, state_s3,
                    state_bn_conv, state_bn_gru, state_la_k, state_la_v, state_la_valid):
            return self.inner.forward_streaming_step(
                stft, state_in_delay, state_s1, state_s2, state_s3,
                state_bn_conv, state_bn_gru, state_la_k, state_la_v, state_la_valid,
                unroll_gru=True,
            )

    wrapper = OnnxExplicitStateWrapper(model).eval()
    state0 = model.init_streaming_state(batch_size=1, device="cpu", dtype=torch.float32)
    state_shapes = {nm: list(state0[nm].shape) for nm in STATE_NAMES}
    state_floats = int(sum(int(np.prod(s)) for s in state_shapes.values()))
    report["model"].update({
        "state_shapes": state_shapes,
        "state_floats": state_floats,
        "state_mib_fp32": state_floats * 4 / (1024 * 1024),
    })
    dummy = (torch.zeros(1, 4, 2049, CHUNK_FRAMES, dtype=torch.float32),
             *(state0[nm].clone() for nm in STATE_NAMES))
    input_names = ["stft"] + [f"state_{nm}" for nm in STATE_NAMES]
    output_names = ["vocals_stft", "vocal_prob"] + [f"new_{nm}" for nm in STATE_NAMES]
    fp32_path = out_dir / "starry-stream-v1-fp32.onnx"
    export_label = None
    export_errors = []
    for label, extra in [("legacy", {"dynamo": False}), ("dynamo", {"dynamo": True}), ("default", {})]:
        try:
            print(f"exporting ONNX with {label} exporter...", flush=True)
            torch.onnx.export(
                wrapper, dummy, str(fp32_path),
                input_names=input_names, output_names=output_names,
                opset_version=17, do_constant_folding=True, export_params=True,
                **extra,
            )
            export_label = label
            break
        except Exception as error:
            export_errors.append({"attempt": label, "error": repr(error), "trace": traceback.format_exc()})
            print(f"ONNX export attempt {label} failed: {error!r}", flush=True)
            traceback.print_exc()
            if fp32_path.exists():
                fp32_path.unlink()
    report["export"] = {"ok": export_label is not None, "exporter": export_label, "errors": export_errors}
    if export_label is None:
        print("ALL ONNX EXPORT ATTEMPTS FAILED", file=sys.stderr)
        (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        return 3

    fp32_size = fp32_path.stat().st_size
    om = onnx.load(str(fp32_path))
    onnx.checker.check_model(om)
    ops = Counter(n.op_type for n in om.graph.node)
    report["export"].update({
        "file_bytes": fp32_size,
        "file_mib": fp32_size / (1024 * 1024),
        "nodes": len(om.graph.node),
        "initializers": len(om.graph.initializer),
        "op_types": dict(ops.most_common()),
    })
    print(f"exported FP32 ONNX: {fp32_size / (1024*1024):.2f} MiB, {len(om.graph.node)} nodes, exporter={export_label}", flush=True)

    mix = synth_mix(2.0)
    n, mix_ext = prepare_stream(mix)
    out_names = ["vocals_stft", "vocal_prob"] + [f"new_{nm}" for nm in STATE_NAMES]
    print("running PyTorch nn.GRU reference...", flush=True)
    t0 = time.perf_counter()
    ref_wave, ref_steps = run_pytorch_reference(model, mix_ext, torch, StreamingSTFTProcessor, unroll_gru=False)
    ref_wall = time.perf_counter() - t0
    print(f"PyTorch reference done in {ref_wall:.2f}s", flush=True)
    session_fp32 = make_session(fp32_path, threads=2)
    print("running PyTorch unroll vs ONNX FP32 lockstep parity...", flush=True)
    parity = run_parity_lockstep(model, session_fp32, mix_ext, torch, StreamingSTFTProcessor, out_names)
    ref_align = ref_wave[:, MODEL_DELAY:MODEL_DELAY + n]
    py_align = parity["py_wave"][:, MODEL_DELAY:MODEL_DELAY + n]
    onnx_align = parity["onnx_wave"][:, MODEL_DELAY:MODEL_DELAY + n]
    report["parity"] = {
        "input_length_samples": n,
        "chunks": len(ref_steps),
        "torch_unroll_vs_nn_gru_waveform": diff_metrics(ref_align, py_align),
        "onnx_fp32_vs_torch_unroll_waveform": diff_metrics(py_align, onnx_align),
        "onnx_fp32_vs_torch_unroll_chunk_stft_max_abs": parity["chunk_stft_max_abs"],
        "onnx_fp32_vs_torch_unroll_chunk_vocal_prob_max_abs": parity["chunk_vocal_prob_max_abs"],
        "onnx_fp32_vs_torch_unroll_state_max_abs": parity["state_max_abs"],
        "pytorch_nn_gru_wall_sec": ref_wall,
        "pytorch_nn_gru_step_stats_2threads": stats_ms(ref_steps),
        "pytorch_unroll_step_stats_2threads": stats_ms(parity["py_step_ms"]),
        "onnx_fp32_step_stats_2threads": stats_ms(parity["onnx_step_ms"]),
    }
    print("== PARITY ==", flush=True)
    print(json.dumps(report["parity"], indent=2), flush=True)

    int8_path = out_dir / "starry-stream-v1-int8-dynamic.onnx"
    quant_report = {"ok": False}
    try:
        from onnxruntime.quantization import QuantType, quantize_dynamic
        print("running dynamic INT8 quantization...", flush=True)
        quantize_dynamic(str(fp32_path), str(int8_path), weight_type=QuantType.QInt8)
        om_q = onnx.load(str(int8_path))
        onnx.checker.check_model(om_q)
        session_q = make_session(int8_path, threads=2)
        int8_wave, int8_steps = run_onnx_wave(session_q, mix_ext, torch, StreamingSTFTProcessor, out_names)
        int8_align = int8_wave[:, MODEL_DELAY:MODEL_DELAY + n]
        quant_report = {
            "ok": True,
            "file_bytes": int8_path.stat().st_size,
            "file_mib": int8_path.stat().st_size / (1024 * 1024),
            "vs_torch_unroll_waveform": diff_metrics(py_align, int8_align),
            "vs_fp32_waveform": diff_metrics(onnx_align, int8_align),
            "onnx_int8_step_stats_2threads": stats_ms(int8_steps),
            "op_types": dict(Counter(n.op_type for n in om_q.graph.node).most_common()),
        }
        print("quantization ok:", json.dumps(quant_report, indent=2), flush=True)
    except Exception as error:
        quant_report = {"ok": False, "error": repr(error), "trace": traceback.format_exc()}
        print("quantization failed:", error, flush=True)
        traceback.print_exc()
    report["quantization"] = quant_report

    # --- Static QDQ quantization with protected small layers (the actual hope for ARM int8). ---
    from onnxruntime.quantization import (
        CalibrationDataReader, CalibrationMethod, QuantFormat, QuantType, quantize_static,
    )

    class StaticCalibrationReader(CalibrationDataReader):
        def __init__(self, fp32_sess, chunks):
            self.session = fp32_sess
            self.chunks = chunks
            self.idx = 0
            shapes = {i.name: tuple(i.shape) for i in fp32_sess.get_inputs()}
            self.shapes = {nm: shapes[f"state_{nm}"] for nm in STATE_NAMES}
            self.state = {nm: np.zeros(self.shapes[nm], dtype=np.float32) for nm in STATE_NAMES}

        def get_next(self):
            if self.idx >= len(self.chunks):
                return None
            chunk = self.chunks[self.idx]
            self.idx += 1
            feed = {"stft": chunk}
            feed.update({f"state_{nm}": self.state[nm].copy() for nm in STATE_NAMES})
            try:
                outs = self.session.run(out_names, feed)
                self.state = {
                    nm: np.ascontiguousarray(outs[2 + i], dtype=np.float32)
                    for i, nm in enumerate(STATE_NAMES)
                }
            except Exception:
                pass
            return feed

        def rewind(self):
            self.idx = 0
            self.state = {nm: np.zeros(self.shapes[nm], dtype=np.float32) for nm in STATE_NAMES}

    # Real music clips for calibration/evaluation (44.1 kHz stereo MP3s fetched by the POC workflow).
    real_clips = {}
    clip_info = {}
    if args.audio_dir and args.audio_dir.is_dir():
        try:
            import soundfile as sf
            for name, fname in (("demucs_test", "demucs_test.mp3"), ("spleeter_example", "spleeter_audio_example.mp3")):
                p = args.audio_dir / fname
                if not p.is_file():
                    continue
                data, sr = sf.read(str(p), dtype="float32", always_2d=True)
                if sr != SR:
                    print(f"skipping {fname}: sample rate {sr} != {SR}", flush=True)
                    continue
                clip = np.ascontiguousarray(data.T.astype(np.float32))
                if clip.shape[1] > 30 * SR:
                    clip = clip[:, : 30 * SR]
                real_clips[name] = clip
                clip_info[name] = {"sha256": sha256_file(p), "samples": int(clip.shape[1]), "seconds": float(clip.shape[1] / SR)}
        except Exception as error:
            print("real clip loading failed:", repr(error), flush=True)

    calib_chunks = []
    if real_clips:
        calib_source = "real_music_head_32_chunks_each"
        for name, clip in real_clips.items():
            head = clip[:, : min(clip.shape[1], int(3 * SR))]
            _, head_ext = prepare_stream(head)
            proc_calib = StreamingSTFTProcessor(device="cpu")
            taken = 0
            for pos in range(0, head_ext.shape[1], CHUNK_SAMPLES):
                wav = torch.from_numpy(head_ext[:, pos:pos + CHUNK_SAMPLES][None, :, :])
                calib_chunks.append(np.ascontiguousarray(proc_calib.analysis(wav).numpy(), dtype=np.float32))
                taken += 1
                if len(calib_chunks) >= 64 or taken >= 32:
                    break
            if len(calib_chunks) >= 64:
                break
    else:
        calib_source = "synthetic"
        for mix_ext_calib in (
            prepare_stream(synth_mix(2.0, seed=20261230, variant=0))[1],
            prepare_stream(synth_mix(2.0, seed=42, variant=1))[1],
        ):
            proc_calib = StreamingSTFTProcessor(device="cpu")
            for pos in range(0, mix_ext_calib.shape[1], CHUNK_SAMPLES):
                wav = torch.from_numpy(mix_ext_calib[:, pos:pos + CHUNK_SAMPLES][None, :, :])
                calib_chunks.append(np.ascontiguousarray(proc_calib.analysis(wav).numpy(), dtype=np.float32))
                if len(calib_chunks) >= 64:
                    break
            if len(calib_chunks) >= 64:
                break
    print(f"calibration chunks: {len(calib_chunks)} source={calib_source}", flush=True)

    # Protected small layers: final mask/residual decoder, VAD head, and tiny gate/value/pointwise
    # projections (mirrors the CoreML Protected-W8 weight_threshold idea as closely as QDQ allows).
    qdq_exclude_substrings = (
        "/dec1/", "/vad_head/", "/fusion/gate_conv/", "/fusion/val_conv/", "/to_gates/", "/dw_gate/",
    )
    qdq_excluded = [
        n.name for n in om.graph.node
        if any(sub in n.name for sub in qdq_exclude_substrings)
    ]

    # Evaluation clips: held-out tail (last 6 s) of each real clip; calibration only saw the first <=3 s.
    eval_sets = []
    if real_clips:
        eval_kind = "real_music_heldout_tail_6s"
        for name, clip in real_clips.items():
            tail = clip[:, max(0, clip.shape[1] - int(6 * SR)):]
            ev_n, ev_ext = prepare_stream(tail)
            eval_sets.append((name, ev_n, ev_ext))
    else:
        eval_kind = "synthetic_heldout"
        ev_n, ev_ext = prepare_stream(synth_mix(2.0, seed=777, variant=1))
        eval_sets.append(("synthetic", ev_n, ev_ext))

    eval_fp32 = {}
    for name, ev_n, ev_ext in eval_sets:
        w, _ = run_onnx_wave(session_fp32, ev_ext, torch, StreamingSTFTProcessor, out_names)
        eval_fp32[name] = w[:, MODEL_DELAY:MODEL_DELAY + ev_n]

    report["static_qdq"] = {
        "calibration_source": calib_source,
        "calibration_chunks": len(calib_chunks),
        "excluded_nodes": len(qdq_excluded),
        "clips": clip_info,
        "eval_kind": eval_kind,
        "variants": {},
    }

    qdq_variants = [
        ("qdq_conv_minmax", ["Conv"], CalibrationMethod.MinMax, {}),
        ("qdq_conv_matmul_minmax", ["Conv", "MatMul"], CalibrationMethod.MinMax, {}),
        ("qdq_conv_pct99", ["Conv"], CalibrationMethod.Percentile, {
            "CalibPercentile": 99.99, "CalibTensorRangeSymmetric": False,
        }),
        ("qdq_conv_matmul_pct99", ["Conv", "MatMul"], CalibrationMethod.Percentile, {
            "CalibPercentile": 99.99, "CalibTensorRangeSymmetric": False,
        }),
    ]
    qdq_ok_paths = {}
    for variant_name, op_types, calib_method, calib_extra in qdq_variants:
        qdq_path = out_dir / f"starry-stream-v1-{variant_name}.onnx"
        try:
            print(f"running static QDQ variant {variant_name} (ops={op_types}, calib={calib_method.name}, exclude={len(qdq_excluded)} nodes)...", flush=True)
            reader = StaticCalibrationReader(session_fp32, calib_chunks)
            extra_options = {
                "ActivationSymmetric": False,
                "WeightSymmetric": True,
                "DedicatedQDQPair": False,
            }
            extra_options.update(calib_extra)
            quantize_static(
                str(fp32_path), str(qdq_path), reader,
                quant_format=QuantFormat.QDQ,
                op_types_to_quantize=op_types,
                per_channel=True,
                reduce_range=False,
                activation_type=QuantType.QUInt8,
                weight_type=QuantType.QInt8,
                nodes_to_exclude=qdq_excluded,
                calibrate_method=calib_method,
                extra_options=extra_options,
            )
            om_q = onnx.load(str(qdq_path))
            onnx.checker.check_model(om_q)
            session_q = make_session(qdq_path, threads=2)
            eval_results = {}
            for name, ev_n, ev_ext in eval_sets:
                qw, _ = run_onnx_wave(session_q, ev_ext, torch, StreamingSTFTProcessor, out_names)
                qa = qw[:, MODEL_DELAY:MODEL_DELAY + ev_n]
                eval_results[name] = diff_metrics(eval_fp32[name], qa)
            ops_q = Counter(node.op_type for node in om_q.graph.node)
            q_report = {
                "ok": True,
                "op_types_to_quantize": op_types,
                "calibration_method": calib_method.name,
                "calibration_extra": calib_extra,
                "file_bytes": qdq_path.stat().st_size,
                "file_mib": qdq_path.stat().st_size / (1024 * 1024),
                "eval_results": eval_results,
                "op_types": dict(ops_q.most_common(20)),
            }
            report["static_qdq"]["variants"][variant_name] = q_report
            qdq_ok_paths[variant_name] = qdq_path
            print(f"static QDQ {variant_name} ok:", json.dumps(q_report, indent=2), flush=True)
        except Exception as error:
            report["static_qdq"]["variants"][variant_name] = {
                "ok": False,
                "op_types_to_quantize": op_types,
                "calibration_method": calib_method.name,
                "calibration_extra": calib_extra,
                "error": repr(error),
                "trace": traceback.format_exc(),
            }
            print(f"static QDQ {variant_name} failed: {error!r}", flush=True)
            traceback.print_exc()
    proc_bench = StreamingSTFTProcessor(device="cpu")
    bench_stft = [np.ascontiguousarray(proc_bench.analysis(torch.from_numpy(mix_ext[:, pos:pos + CHUNK_SAMPLES][None, :, :])).numpy(), dtype=np.float32)
                  for pos in range(0, mix_ext.shape[1], CHUNK_SAMPLES)]
    bench = {"note": "x86_64 GitHub runner, not Android", "chunk_ms": CHUNK_MS, "onnx": {}, "torch": {}}
    has_xnnpack = "XnnpackExecutionProvider" in report["env"]["ort_providers"]
    for threads in (1, 2, 4):
        bench["onnx"][f"fp32_t{threads}"] = benchmark_onnx(fp32_path, bench_stft, out_names, threads=threads)
        if quant_report.get("ok"):
            bench["onnx"][f"int8_t{threads}"] = benchmark_onnx(int8_path, bench_stft, out_names, threads=threads)
        for qdq_name, qdq_path in qdq_ok_paths.items():
            bench["onnx"][f"{qdq_name}_t{threads}"] = benchmark_onnx(qdq_path, bench_stft, out_names, threads=threads)
        if has_xnnpack:
            try:
                bench["onnx"][f"fp32_xnnpack_t{threads}"] = benchmark_onnx(fp32_path, bench_stft, out_names, threads=threads, provider="XnnpackExecutionProvider")
                if quant_report.get("ok"):
                    bench["onnx"][f"int8_xnnpack_t{threads}"] = benchmark_onnx(int8_path, bench_stft, out_names, threads=threads, provider="XnnpackExecutionProvider")
            except Exception as error:
                bench["onnx"][f"xnnpack_error_t{threads}"] = {"error": repr(error)}
        bench["torch"][f"unroll_t{threads}"] = benchmark_torch(model, bench_stft, torch, threads=threads, unroll_gru=True)
        bench["torch"][f"nn_gru_t{threads}"] = benchmark_torch(model, bench_stft, torch, threads=threads, unroll_gru=False)
    report["benchmark"] = bench
    print("== BENCHMARK ==", flush=True)
    print(json.dumps(bench, indent=2), flush=True)

    (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    lines = [
        "# StarryStream v1 POC report",
        "",
        f"- Environment: Python {report['env']['python']}, torch {report['env']['torch']}, onnx {report['env']['onnx']}, onnxruntime {report['env']['onnxruntime']}, providers={report['env']['ort_providers']}, CPU `{report['env']['cpu_model']}` ({report['env']['cpu_count']} cores)",
        f"- Pinned StarryStream commit: `{report['pinned']['starry_stream_commit']}`; checkpoint SHA-256 `{cpk_sha}` (match={report['pinned']['sha_match']})",
        f"- Chunk: {CHUNK_SAMPLES} samples at 44.1 kHz = {CHUNK_MS:.2f} ms; model delay: {MODEL_DELAY} samples",
        f"- ONNX FP32: {fp32_size / (1024*1024):.2f} MiB, {len(om.graph.node)} nodes, exporter: `{export_label}`",
        f"- States: {state_floats:,} floats = {report['model']['state_mib_fp32']:.2f} MiB FP32",
        "",
        "## Parity (synthetic stereo signal, 2.0 s)",
        "",
        f"- torch unroll vs nn.GRU: max_abs={report['parity']['torch_unroll_vs_nn_gru_waveform']['max_abs']:.3e}, SNR={report['parity']['torch_unroll_vs_nn_gru_waveform']['snr_db']:.1f} dB",
        f"- ONNX FP32 vs torch unroll: max_abs={report['parity']['onnx_fp32_vs_torch_unroll_waveform']['max_abs']:.3e}, SNR={report['parity']['onnx_fp32_vs_torch_unroll_waveform']['snr_db']:.1f} dB",
        f"- Chunk STFT max_abs={report['parity']['onnx_fp32_vs_torch_unroll_chunk_stft_max_abs']:.3e}, vocal_prob max_abs={report['parity']['onnx_fp32_vs_torch_unroll_chunk_vocal_prob_max_abs']:.3e}",
        f"- Max state abs error: `{json.dumps({k: round(v, 8) for k, v in parity['state_max_abs'].items()})}`",
        "",
        "## Quantization (dynamic INT8)",
        "",
    ]
    if quant_report.get("ok"):
        lines += [
            f"- Size: {quant_report['file_mib']:.2f} MiB (vs FP32 {fp32_size/(1024*1024):.2f} MiB)",
            f"- INT8 vs torch unroll: max_abs={quant_report['vs_torch_unroll_waveform']['max_abs']:.3e}, SNR={quant_report['vs_torch_unroll_waveform']['snr_db']:.1f} dB",
            f"- INT8 vs FP32: max_abs={quant_report['vs_fp32_waveform']['max_abs']:.3e}, SNR={quant_report['vs_fp32_waveform']['snr_db']:.1f} dB",
        ]
    else:
        lines.append(f"- Failed: `{quant_report.get('error')}`")
    lines += [
        "",
        f"## Static QDQ quantization (protected small layers, per-channel; calibration={report['static_qdq']['calibration_source']}, eval={report['static_qdq']['eval_kind']})",
        "",
    ]
    for name, v in report["static_qdq"]["variants"].items():
        if v.get("ok"):
            lines.append(f"- **{name}** (ops={v['op_types_to_quantize']}, calib={v.get('calibration_method')}, {v['file_mib']:.2f} MiB):")
            for clip, m in v["eval_results"].items():
                lines.append(
                    f"  - {clip}: SNR={m['snr_db']:.1f} dB, max_abs={m['max_abs']:.3e}, "
                    f"err_rms={m['err_rms_dbfs']:.1f} dBFS (ref_rms={m['ref_rms']:.4f})"
                )
        else:
            lines.append(f"- **{name}**: FAILED `{v.get('error')}`")
    lines += ["", "## CPU benchmark (x86_64 runner, model step only)", "", "| model | threads | mean ms | p95 ms | p99 ms | rt factor p95 |", "| --- | ---: | ---: | ---: | ---: | ---: |"]
    for key, s in bench["onnx"].items():
        if "mean_ms" not in s:
            continue
        model_name, t = key.rsplit("_t", 1)
        lines.append(f"| ONNX {model_name} | {t} | {s['mean_ms']:.2f} | {s['p95_ms']:.2f} | {s['p99_ms']:.2f} | {s['rt_factor_p95']:.2f}x |")
    for key, s in bench["torch"].items():
        model_name, t = key.rsplit("_t", 1)
        lines.append(f"| Torch {model_name} | {t} | {s['mean_ms']:.2f} | {s['p95_ms']:.2f} | {s['p99_ms']:.2f} | {s['rt_factor_p95']:.2f}x |")
    lines += ["", f"> {report['env']['note']}", ""]
    md = "\n".join(lines)
    (out_dir / "report.md").write_text(md, encoding="utf-8")
    print("== REPORT ==", flush=True)
    print(md, flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
