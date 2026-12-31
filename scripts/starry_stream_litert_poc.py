#!/usr/bin/env python3
"""StarryStream v1 LiteRT Torch POC: convert explicit-state PyTorch wrapper to TFLite and verify parity."""
from __future__ import annotations

import argparse
import hashlib
import itertools
import json
import platform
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
    """Match TFLite inputs/outputs to expected order, by name where available, else shape/order."""
    in_d = interp.get_input_details()
    out_d = interp.get_output_details()
    errs = []
    # Inputs: assign each TFLite input a role from expected list.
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
            if s in nm:
                if j not in used:
                    in_roles[i] = j
                    used.add(j)
                    break
    # Remaining unmapped: assign by shape/order.
    for i, d in enumerate(in_d):
        if in_roles[i] is not None:
            continue
        actual = tuple(int(x) for x in d["shape"])
        cands = [j for j, exp in enumerate(EXPECTED_INPUT_SHAPES) if j not in used and find_perm(exp, actual) is not None]
        if len(cands) == 1:
            in_roles[i] = cands[0]
            used.add(cands[0])
        else:
            # prefer shape-ordered positional remaining
            rem = [j for j in range(len(EXPECTED_INPUT_SHAPES)) if j not in used]
            if rem:
                in_roles[i] = rem[0]
                used.add(rem[0])
    in_spec = []
    for i, d in enumerate(in_d):
        role = in_roles[i]
        if role is None:
            errs.append(f"unmapped input {d['name']} shape {tuple(int(x) for x in d['shape'])}")
            continue
        exp = EXPECTED_INPUT_SHAPES[role]
        actual = tuple(int(x) for x in d["shape"])
        p = find_perm(exp, actual)
        if p is None:
            errs.append(f"input {d['name']} actual {actual} not permutation of expected {exp}")
            continue
        in_spec.append({"detail_index": i, "role": role, "perm": p, "expected": exp, "actual": actual, "name": d["name"]})
    # Outputs: positional if count matches and names unknown; else match names.
    out_roles = [None] * len(out_d)
    if len(out_d) == len(EXPECTED_OUTPUT_SHAPES):
        # Try name matching first for stft/prob/state; then fill positional by shape.
        used_o = set()
        for i, d in enumerate(out_d):
            nm = d["name"].split(":")[0].lower()
            if "vocals_stft" in nm:
                out_roles[i] = 0; used_o.add(0)
            elif "vocal_prob" in nm:
                out_roles[i] = 1; used_o.add(1)
            else:
                for j, s in enumerate(STATE_NAMES, start=2):
                    if s in nm and j not in used_o:
                        out_roles[i] = j; used_o.add(j); break
        if any(v is None for v in out_roles):
            # fallback positional for all
            out_roles = list(range(len(EXPECTED_OUTPUT_SHAPES)))
    else:
        errs.append(f"unexpected output count {len(out_d)} vs {len(EXPECTED_OUTPUT_SHAPES)}")
    out_spec = []
    for i, d in enumerate(out_d):
        role = out_roles[i]
        if role is None:
            errs.append(f"unmapped output {d['name']}")
            continue
        exp = EXPECTED_OUTPUT_SHAPES[role]
        actual = tuple(int(x) for x in d["shape"])
        p = find_perm(exp, actual)
        if p is None:
            errs.append(f"output {d['name']} actual {actual} not permutation of expected {exp}")
            continue
        out_spec.append({"detail_index": i, "role": role, "perm_inv": inverse_perm(p), "expected": exp, "actual": actual, "name": d["name"]})
    return in_spec, out_spec, errs


def run_tflite(interp, in_spec, out_spec, chunks, torch_wrapper, torch):
    in_d = interp.get_input_details()
    out_d = interp.get_output_details()
    state = [np.zeros(sh, dtype=np.float32) for sh in STATE_SHAPES]
    results = []
    for ch in chunks:
        for spec in in_spec:
            role = spec["role"]
            arr = ch if role == 0 else state[role - 1]
            interp.set_tensor(in_d[spec["detail_index"]]["index"], np.ascontiguousarray(np.transpose(arr, spec["perm"]), dtype=np.float32))
        interp.invoke()
        raw_out = [None] * len(EXPECTED_OUTPUT_SHAPES)
        for spec in out_spec:
            raw = interp.get_tensor(out_d[spec["detail_index"]]["index"])
            trans = np.transpose(raw, spec["perm_inv"])
            if tuple(trans.shape) != spec["expected"]:
                raise RuntimeError(f"output role {spec['role']} shape {trans.shape} != {spec['expected']}")
            raw_out[spec["role"]] = np.ascontiguousarray(trans, dtype=np.float32)
        state = [np.array(raw_out[2 + j], copy=True) for j in range(len(STATE_NAMES))]
        results.append({"vocals_stft": np.array(raw_out[0], copy=True), "vocal_prob": np.array(raw_out[1], copy=True)})
    return results, state


def run_torch(wrapper, chunks, torch):
    state = [torch.zeros(sh, dtype=torch.float32) for sh in STATE_SHAPES]
    results = []
    with torch.no_grad():
        for ch in chunks:
            args = (torch.from_numpy(ch), *state)
            out = wrapper(*args)
            state = [o.detach().clone() for o in out[2:]]
            results.append({"vocals_stft": out[0].detach().cpu().numpy(), "vocal_prob": out[1].detach().cpu().numpy()})
    return results, [s.detach().cpu().numpy() for s in state]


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
    # litert-torch 0.9 layout pass has no rewriter for aten.amax; aten.max.dim is equivalent.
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
        "env": {
            "python": platform.python_version(),
            "platform": platform.platform(),
            "torch": torch.__version__,
            "litert_torch": getattr(litert_torch, "__version__", "unknown"),
            "ai_edge_litert": getattr(ai_edge_litert, "__version__", "unknown"),
            "numpy": np.__version__,
        },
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

    interp = make_interpreter(tflite_path, threads=2)
    report["io"] = {
        "inputs": [(d["name"], tuple(int(x) for x in d["shape"])) for d in interp.get_input_details()],
        "outputs": [(d["name"], tuple(int(x) for x in d["shape"])) for d in interp.get_output_details()],
    }
    print("TFLite IO:", json.dumps(report["io"]), flush=True)
    in_spec, out_spec, errs = match_io(interp)
    report["io_mapping"] = {"inputs": in_spec, "outputs": out_spec, "errors": errs}
    if errs:
        print("IO mapping errors:", errs, flush=True)
        (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        return 4

    # Parity: synthetic chunk + real audio tail 2s (state loop).
    try:
        torch_syn, torch_syn_state = run_torch(wrapper, [stft_np], torch)
        tfl_syn, tfl_syn_state = run_tflite(interp, in_spec, out_spec, [stft_np], wrapper, torch)
        report["synthetic_parity"] = compare(torch_syn, tfl_syn, torch_syn_state, tfl_syn_state)
        print("synthetic parity:", json.dumps(report["synthetic_parity"], indent=2), flush=True)
    except Exception as err:
        report["synthetic_error"] = repr(err)
        report["synthetic_trace"] = traceback.format_exc()
        print("synthetic eval failed:", repr(err), flush=True)
        traceback.print_exc()

    if args.audio_dir and args.audio_dir.is_dir():
        for name, fname in (("spleeter_example", "spleeter_audio_example.mp3"), ("demucs_test", "demucs_test.mp3")):
            p = args.audio_dir / fname
            if not p.is_file():
                continue
            try:
                chunks = load_audio_chunks(p, tail_seconds=2.0)
                torch_res, torch_state = run_torch(wrapper, chunks, torch)
                tfl_res, tfl_state = run_tflite(interp, in_spec, out_spec, chunks, wrapper, torch)
                report[f"real_parity_{name}"] = compare(torch_res, tfl_res, torch_state, tfl_state)
                print(f"real parity {name}:", json.dumps(report[f"real_parity_{name}"], indent=2), flush=True)
            except Exception as err:
                report[f"real_error_{name}"] = repr(err)
                print(f"real eval {name} failed:", repr(err), flush=True)

    (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print("== REPORT ==", flush=True)
    print(json.dumps(report, indent=2), flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
