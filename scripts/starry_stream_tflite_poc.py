#!/usr/bin/env python3
"""StarryStream v1 TFLite/XNNPACK POC: convert explicit-state PyTorch wrapper to .tflite,
verify parity, and attempt dynamic int8 quantization.
"""
from __future__ import annotations

import argparse
import hashlib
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


def load_starry(starry_dir: Path):
    sys.path.insert(0, str(starry_dir))
    from starry_stream.model import count_parameters, load_checkpoint
    return count_parameters, load_checkpoint


def diff_metrics(ref: np.ndarray, test: np.ndarray) -> dict:
    ref = ref.astype(np.float64)
    test = test.astype(np.float64)
    err = test - ref
    e = float(np.sum(err * err))
    r = float(np.sum(ref * ref))
    return {
        "max_abs": float(np.max(np.abs(err))) if err.size else 0.0,
        "mean_abs": float(np.mean(np.abs(err))) if err.size else 0.0,
        "snr_db": float(10.0 * np.log10(max(r, 1e-30) / max(e, 1e-30))),
        "err_rms": float(np.sqrt(e / max(1, err.size))),
        "max_ref": float(np.max(np.abs(ref))) if ref.size else 0.0,
    }


def make_interpreter(model_path: Path, threads: int = 2):
    from ai_edge_litert.interpreter import Interpreter
    interp = Interpreter(model_path=str(model_path), num_threads=threads)
    interp.allocate_tensors()
    return interp


def tflite_details(interp):
    inputs = []
    for d in interp.get_input_details():
        inputs.append({"name": d["name"], "shape": tuple(int(x) for x in d["shape"]), "dtype": str(d["dtype"])})
    outputs = []
    for d in interp.get_output_details():
        outputs.append({"name": d["name"], "shape": tuple(int(x) for x in d["shape"]), "dtype": str(d["dtype"])})
    return inputs, outputs


def run_tflite_one(interp, stft: np.ndarray, state: list[np.ndarray]):
    """Feed one chunk (matching by input order/shape), return list of outputs."""
    in_details = interp.get_input_details()
    out_details = interp.get_output_details()
    stft_f = np.ascontiguousarray(stft, dtype=np.float32)
    values = []
    # Inputs: map by unique stft shape; remaining arrays in state order (all state/mostly unique; la_k/la_v same shape).
    state_iter = iter(state)
    for d in in_details:
        shape = tuple(int(x) for x in d["shape"])
        if shape == STFT_SHAPE:
            arr = stft_f
        else:
            arr = None
            for idx, nm in enumerate(STATE_NAMES):
                if shape == STATE_SHAPES[idx]:
                    # Prefer the next unused matching state; la_k/la_v share shape, both zero in caller order.
                    arr = state[idx]
                    break
            if arr is None:
                arr = np.zeros(shape, dtype=np.float32)
        interp.set_tensor(d["index"], np.ascontiguousarray(arr, dtype=np.float32))
        values.append((d["name"], shape))
    interp.invoke()
    outs = [interp.get_tensor(d["index"]) for d in out_details]
    return outs, values


def compare_outputs(ref_list, test_list, ref_names=None, test_names=None):
    ref_by_name = {ref_names[i]: ref_list[i] for i in range(len(ref_list))} if ref_names else None
    test_by_name = {test_names[i]: test_list[i] for i in range(len(test_list))} if test_names else None
    if ref_by_name and test_by_name and set(ref_by_name).issubset(set(test_by_name)):
        return {nm: diff_metrics(ref_by_name[nm], test_by_name[nm]) for nm in ref_by_name}
    n = min(len(ref_list), len(test_list))
    return {f"output_{i}": diff_metrics(ref_list[i], test_list[i]) for i in range(n)}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--starry-dir", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    args = ap.parse_args()
    starry_dir = args.starry_dir.resolve()
    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    import torch
    import litert_torch
    import ai_edge_litert

    count_parameters, load_checkpoint = load_starry(starry_dir)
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
        "pinned": {
            "starry_stream_commit": __import__("subprocess").check_output(["git", "-C", str(starry_dir), "rev-parse", "HEAD"], text=True).strip(),
            "checkpoint_sha256": cpk_sha,
            "expected_sha256": EXPECTED_CPK_SHA256,
            "sha_match": cpk_sha == EXPECTED_CPK_SHA256,
        },
    }
    print("env:", json.dumps(report["env"]), flush=True)
    if cpk_sha != EXPECTED_CPK_SHA256:
        print("checkpoint hash mismatch", file=sys.stderr)
        return 2

    model = load_checkpoint(cpk, map_location="cpu")
    report["model"] = {"params": count_parameters(model)}
    import torch.nn as nn

    class ExplicitStateWrapper(nn.Module):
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

    wrapper = ExplicitStateWrapper(model).eval()
    state0 = model.init_streaming_state(batch_size=1, device="cpu", dtype=torch.float32)
    stft_np = synth_stft()
    sample_inputs = (torch.from_numpy(stft_np), *(state0[nm].clone() for nm in STATE_NAMES))
    report["input_shapes"] = [tuple(sample_inputs[0].shape)] + [tuple(sample_inputs[i + 1].shape) for i in range(9)]

    print("running litert_torch.convert ...", flush=True)
    try:
        t0 = time.perf_counter()
        edge_model = litert_torch.convert(wrapper, sample_inputs)
        convert_s = time.perf_counter() - t0
        fp32_tflite = out_dir / "starry-stream-v1-fp32.tflite"
        edge_model.export(str(fp32_tflite))
        report["convert"] = {
            "ok": True,
            "seconds": convert_s,
            "file_bytes": fp32_tflite.stat().st_size,
            "file_mib": fp32_tflite.stat().st_size / (1024 * 1024),
            "sha256": sha256_file(fp32_tflite),
        }
        print("converted:", json.dumps(report["convert"]), flush=True)
    except Exception as error:
        report["convert"] = {"ok": False, "error": repr(error), "trace": traceback.format_exc()}
        print("CONVERSION FAILED:", repr(error), flush=True)
        traceback.print_exc()
        (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        return 3

    # PyTorch reference single-chunk outputs.
    with torch.no_grad():
        torch_outputs = [t.detach().cpu().numpy() for t in wrapper(*sample_inputs)]
    states_np = [state0[nm].numpy() for nm in STATE_NAMES]

    interp = make_interpreter(fp32_tflite, threads=2)
    in_d, out_d = tflite_details(interp)
    report["fp32_tflite"] = {"inputs": in_d, "outputs": out_d}
    print("TFLite inputs:", json.dumps(in_d), flush=True)
    print("TFLite outputs:", json.dumps(out_d), flush=True)
    tflite_outs, input_values = run_tflite_one(interp, stft_np, states_np)
    expected_out_names = ["vocals_stft", "vocal_prob"] + [f"new_{nm}" for nm in STATE_NAMES]
    out_names_tflite = [d["name"] for d in interp.get_output_details()]
    # Match by positional order (export keeps wrapper return order); also report name-based metrics.
    parity = compare_outputs(torch_outputs, tflite_outs, expected_out_names, out_names_tflite)
    report["parity_fp32"] = {"input_mapping": input_values, "output_names": out_names_tflite, "metrics": parity}
    print("FP32 TFLite parity:", json.dumps(parity, indent=2), flush=True)

    # Dynamic int8 quantization via LiteRT Quantizer (weights int8, fp32 activations).
    dyn_report = {"ok": False}
    try:
        from litert_quantizer import quantizer, recipe
        print("trying dynamic int8 quantization...", flush=True)
        qt = quantizer.Quantizer(str(fp32_tflite))
        qt.load_quantization_recipe(recipe.dynamic_wi8_afp32())
        qmodel = qt.quantize()
        dyn_path = out_dir / "starry-stream-v1-dynamic-int8.tflite"
        qmodel.export_model(str(dyn_path))
        interp_q = make_interpreter(dyn_path, threads=2)
        q_outs, _ = run_tflite_one(interp_q, stft_np, states_np)
        q_parity = compare_outputs(tflite_outs, q_outs, out_names_tflite, out_names_tflite)
        dyn_report = {
            "ok": True,
            "file_bytes": dyn_path.stat().st_size,
            "file_mib": dyn_path.stat().st_size / (1024 * 1024),
            "sha256": sha256_file(dyn_path),
            "parity_vs_fp32_tflite": q_parity,
        }
        print("dynamic int8 ok:", json.dumps(dyn_report, indent=2), flush=True)
    except Exception as error:
        dyn_report = {"ok": False, "error": repr(error), "trace": traceback.format_exc()}
        print("dynamic int8 failed:", repr(error), flush=True)
        traceback.print_exc()
    report["dynamic_int8"] = dyn_report

    (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    md = ["# StarryStream v1 TFLite POC", ""]
    md.append(f"- Env: Python {report['env']['python']}, torch {report['env']['torch']}, litert_torch {report['env']['litert_torch']}, ai_edge_litert {report['env']['ai_edge_litert']}")
    md.append(f"- StarryStream commit `{report['pinned']['starry_stream_commit']}`; checkpoint SHA match={report['pinned']['sha_match']}")
    if report["convert"]["ok"]:
        c = report["convert"]
        md.append(f"- FP32 TFLite: {c['file_mib']:.2f} MiB, convert {c['seconds']:.1f}s, sha256 `{c['sha256']}`")
    else:
        md.append(f"- Conversion FAILED: `{report['convert'].get('error')}`")
    if "parity_fp32" in report:
        md.append("## FP32 TFLite vs PyTorch single chunk")
        for nm, m in report["parity_fp32"]["metrics"].items():
            md.append(f"- {nm}: max_abs={m['max_abs']:.3e}, SNR={m['snr_db']:.1f} dB, max_ref={m['max_ref']:.4f}")
    md.append("## Dynamic int8")
    if dyn_report.get("ok"):
        md.append(f"- Size: {dyn_report['file_mib']:.2f} MiB")
        for nm, m in dyn_report["parity_vs_fp32_tflite"].items():
            md.append(f"- {nm}: max_abs={m['max_abs']:.3e}, SNR={m['snr_db']:.1f} dB")
    else:
        md.append(f"- FAILED: `{dyn_report.get('error')}`")
    md_text = "\n".join(md) + "\n"
    (out_dir / "report.md").write_text(md_text, encoding="utf-8")
    print(md_text, flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
