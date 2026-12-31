#!/usr/bin/env python3
"""StarryStream v1 TFLite/XNNPACK POC via onnx2tf flatbuffer_direct."""
from __future__ import annotations

import argparse
import hashlib
import json
import platform
import shutil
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
EXPECTED_ONNX_SHA256 = "c6535d21ade67499a1604bcfcab72c1ace15a0f373640c5d1d81b2bb6bb3690f"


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


def make_interpreter(path: Path, threads: int = 2):
    try:
        from ai_edge_litert.interpreter import Interpreter
    except Exception:
        from ai_edge_litert.interpreter import Interpreter  # type: ignore
    interp = Interpreter(model_path=str(path), num_threads=threads)
    interp.allocate_tensors()
    return interp


def run_onnx_chunks(onnx_path: Path, chunks: list[np.ndarray]):
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = 2
    so.inter_op_num_threads = 1
    so.enable_cpu_mem_arena = False
    sess = ort.InferenceSession(str(onnx_path), sess_options=so, providers=["CPUExecutionProvider"])
    input_names = [i.name for i in sess.get_inputs()]
    if "stft" not in input_names or any(f"state_{nm}" not in input_names for nm in STATE_NAMES):
        raise RuntimeError(f"unexpected ONNX inputs: {input_names}")
    out_names = ["vocals_stft", "vocal_prob"] + [f"new_{nm}" for nm in STATE_NAMES]
    state = {nm: np.zeros(sh, dtype=np.float32) for nm, sh in zip(STATE_NAMES, STATE_SHAPES)}
    results = []
    for ch in chunks:
        feed = {"stft": ch}
        for nm in STATE_NAMES:
            feed[f"state_{nm}"] = state[nm]
        outs = sess.run(out_names, feed)
        state = {nm: np.ascontiguousarray(outs[2 + i], dtype=np.float32) for i, nm in enumerate(STATE_NAMES)}
        results.append({"vocals_stft": np.array(outs[0], copy=True), "vocal_prob": np.array(outs[1], copy=True)})
    return results, state


def tflite_roles(interp):
    in_details = interp.get_input_details()
    out_details = interp.get_output_details()
    in_roles: dict[str, int] = {}
    used = set()
    for i, d in enumerate(in_details):
        nm = d["name"].split(":")[0].lower()
        if "stft" in nm:
            in_roles["stft"] = i
            used.add(i)
    for i, d in enumerate(in_details):
        if i in used:
            continue
        nm = d["name"].split(":")[0].lower()
        for s in STATE_NAMES:
            if s in nm:
                in_roles["state_" + s] = i
                used.add(i)
                break
    expected_inputs = [("stft", STFT_SHAPE)] + [(f"state_{nm}", sh) for nm, sh in zip(STATE_NAMES, STATE_SHAPES)]
    for role, shape in expected_inputs:
        if role in in_roles:
            continue
        for i, d in enumerate(in_details):
            if i in used:
                continue
            if tuple(int(x) for x in d["shape"]) == shape:
                in_roles[role] = i
                used.add(i)
                break
    missing_in = [role for role, _ in expected_inputs if role not in in_roles]
    if missing_in:
        raise RuntimeError(f"cannot map TFLite inputs {missing_in}; details={[(d['name'], tuple(d['shape'])) for d in in_details]}")

    expected_outputs = ["vocals_stft", "vocal_prob"] + [f"new_{nm}" for nm in STATE_NAMES]
    out_roles: dict[str, int] = {}
    used_out = set()
    for i, d in enumerate(out_details):
        nm = d["name"].split(":")[0].lower()
        for role in expected_outputs:
            if role in nm:
                out_roles[role] = i
                used_out.add(i)
                break
    if len(out_roles) < len(expected_outputs):
        if len(out_details) != len(expected_outputs):
            raise RuntimeError(f"cannot map TFLite outputs; details={[(d['name'], tuple(d['shape'])) for d in out_details]}")
        out_roles = {role: i for i, role in enumerate(expected_outputs)}
        mapping = "positional"
    else:
        mapping = "name"
    return in_roles, out_roles, mapping


def run_tflite_chunks(interp, chunks: list[np.ndarray]):
    in_details = interp.get_input_details()
    out_details = interp.get_output_details()
    in_roles, out_roles, mapping = tflite_roles(interp)
    state = {nm: np.zeros(sh, dtype=np.float32) for nm, sh in zip(STATE_NAMES, STATE_SHAPES)}
    results = []
    for ch in chunks:
        interp.set_tensor(in_details[in_roles["stft"]]["index"], np.ascontiguousarray(ch, dtype=np.float32))
        for nm in STATE_NAMES:
            interp.set_tensor(in_details[in_roles["state_" + nm]]["index"], state[nm])
        interp.invoke()
        voc = np.array(interp.get_tensor(out_details[out_roles["vocals_stft"]]["index"]), copy=True)
        prob = np.array(interp.get_tensor(out_details[out_roles["vocal_prob"]]["index"]), copy=True)
        new_state = {}
        for nm in STATE_NAMES:
            new_state[nm] = np.ascontiguousarray(interp.get_tensor(out_details[out_roles["new_" + nm]]["index"]), dtype=np.float32)
        state = new_state
        results.append({"vocals_stft": voc, "vocal_prob": prob})
    return results, state, mapping


def compare_chunks(ref_results, test_results, ref_states, test_states):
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
        return {
            "snr_db": float(10.0 * np.log10(max(r, 1e-30) / max(e, 1e-30))),
            "max_abs": mx,
            "err_rms": float(np.sqrt(e / max(1, n))),
            "err_rms_dbfs": float(20.0 * np.log10(max(np.sqrt(e / max(1, n)), 1e-12))),
            "ref_max": max(float(np.max(np.abs(a[key]))) for a in ref_results),
        }
    out = {
        "vocals_stft": agg("vocals_stft"),
        "vocal_prob": agg("vocal_prob"),
    }
    state_err = {}
    for nm in STATE_NAMES:
        state_err[nm] = float(np.max(np.abs(ref_states[nm].astype(np.float64) - test_states[nm].astype(np.float64))))
    out["final_state_max_abs"] = state_err
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--onnx", required=True, type=Path)
    ap.add_argument("--out-dir", required=True, type=Path)
    ap.add_argument("--audio-dir", type=Path, default=None)
    args = ap.parse_args()
    onnx_path = args.onnx.resolve()
    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    import onnxruntime as ort
    import onnx2tf

    report: dict = {
        "env": {
            "python": platform.python_version(),
            "platform": platform.platform(),
            "onnxruntime": ort.__version__,
            "onnx2tf": getattr(onnx2tf, "__version__", "unknown"),
            "numpy": np.__version__,
        },
        "input_onnx": {
            "path": str(onnx_path),
            "bytes": onnx_path.stat().st_size,
            "sha256": sha256_file(onnx_path),
            "expected_sha256": EXPECTED_ONNX_SHA256,
            "sha_match": sha256_file(onnx_path) == EXPECTED_ONNX_SHA256,
        },
    }
    if report["input_onnx"]["sha_match"] is False:
        print("ONNX hash mismatch", file=sys.stderr)
        return 2

    conv_dir = out_dir / "onnx2tf_out"
    if conv_dir.exists():
        shutil.rmtree(conv_dir)
    conv_dir.mkdir(parents=True, exist_ok=True)
    print("running onnx2tf conversion (flatbuffer_direct)...", flush=True)
    direct = None
    conv_error = None
    t0 = time.perf_counter()
    try:
        direct = onnx2tf.convert(
            input_onnx_file_path=str(onnx_path),
            output_folder_path=str(conv_dir),
            copy_onnx_input_output_names_to_tflite=True,
            output_dynamic_range_quantized_tflite=True,
            not_use_onnxsim=True,
            tflite_backend="flatbuffer_direct",
            report_op_coverage=True,
        )
    except Exception as error:
        conv_error = repr(error)
        print("conversion with DRQ failed:", repr(error), flush=True)
        traceback.print_exc()
        try:
            direct = onnx2tf.convert(
                input_onnx_file_path=str(onnx_path),
                output_folder_path=str(conv_dir),
                copy_onnx_input_output_names_to_tflite=True,
                not_use_onnxsim=True,
                tflite_backend="flatbuffer_direct",
                report_op_coverage=True,
            )
            conv_error = "retried without DRQ: " + conv_error
        except Exception as error2:
            traceback.print_exc()
            report["convert"] = {"ok": False, "error": repr(error), "retry_error": repr(error2), "trace": traceback.format_exc()}
            (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
            return 3
    convert_s = time.perf_counter() - t0
    tflite_files = sorted(conv_dir.rglob("*.tflite"))
    report["convert"] = {
        "ok": True,
        "seconds": convert_s,
        "error_first": conv_error,
        "direct_outputs": {k: str(v) for k, v in (direct.items() if isinstance(direct, dict) else {})},
        "tflite_files": [{"name": p.name, "path": str(p), "bytes": p.stat().st_size} for p in tflite_files],
    }
    print("converted in %.1fs: %s" % (convert_s, json.dumps(report["convert"]["tflite_files"])), flush=True)
    if not tflite_files:
        print("no tflite output produced", file=sys.stderr)
        (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        return 4

    # Reference inputs: synthetic chunk + real music tail chunks.
    synth = synth_stft()
    audio_chunks = {}
    if args.audio_dir and args.audio_dir.is_dir():
        for name, fname in (("spleeter_example", "spleeter_audio_example.mp3"), ("demucs_test", "demucs_test.mp3")):
            p = args.audio_dir / fname
            if p.is_file():
                try:
                    audio_chunks[name] = load_audio_chunks(p, tail_seconds=2.0)
                    print(f"loaded {name}: {len(audio_chunks[name])} chunks", flush=True)
                except Exception as err:
                    print(f"could not load {fname}: {err}", flush=True)
    real_chunks = audio_chunks.get("spleeter_example") or (next(iter(audio_chunks.values())) if audio_chunks else None)
    onnx_synth, onnx_synth_state = run_onnx_chunks(onnx_path, [synth])
    onnx_real = onnx_real_state = None
    if real_chunks:
        onnx_real, onnx_real_state = run_onnx_chunks(onnx_path, real_chunks)

    report["tflite_models"] = {}
    for tflite in tflite_files:
        model_key = tflite.stem
        try:
            print(f"evaluating {tflite.name} ({tflite.stat().st_size/1024/1024:.2f} MiB)...", flush=True)
            interp = make_interpreter(tflite, threads=2)
            in_details = [{"name": d["name"], "shape": list(map(int, d["shape"]))} for d in interp.get_input_details()]
            out_details = [{"name": d["name"], "shape": list(map(int, d["shape"]))} for d in interp.get_output_details()]
            syn_out, syn_state, mapping = run_tflite_chunks(interp, [synth])
            entry = {
                "file_bytes": tflite.stat().st_size,
                "file_mib": tflite.stat().st_size / (1024 * 1024),
                "io_mapping": mapping,
                "inputs": in_details,
                "outputs": out_details,
                "synthetic_parity": compare_chunks(onnx_synth, syn_out, onnx_synth_state, syn_state),
            }
            if real_chunks and onnx_real is not None:
                real_out, real_state, _ = run_tflite_chunks(interp, real_chunks)
                entry["real_audio_2s_parity"] = compare_chunks(onnx_real, real_out, onnx_real_state, real_state)
            report["tflite_models"][model_key] = entry
            print(json.dumps({k: entry[k] for k in ("file_mib", "io_mapping", "synthetic_parity")}, indent=2), flush=True)
            if "real_audio_2s_parity" in entry:
                print("real_audio_2s_parity:", json.dumps(entry["real_audio_2s_parity"], indent=2), flush=True)
        except Exception as err:
            report["tflite_models"][model_key] = {"error": repr(err), "trace": traceback.format_exc()}
            print(f"evaluation failed for {tflite.name}:", repr(err), flush=True)
            traceback.print_exc()

    (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    md = ["# StarryStream v1 TFLite POC (onnx2tf flatbuffer_direct)", ""]
    md.append(f"- Env: Python {report['env']['python']}, onnxruntime {report['env']['onnxruntime']}, onnx2tf {report['env']['onnx2tf']}, numpy {report['env']['numpy']}")
    md.append(f"- Input ONNX: {onnx_path.stat().st_size} bytes, sha256 match={report['input_onnx']['sha_match']}")
    if report["convert"]["ok"]:
        md.append(f"- Converted in {report['convert']['seconds']:.1f}s; files: " + ", ".join(f"{x['name']} ({x['bytes']/1024/1024:.2f} MiB)" for x in report["convert"]["tflite_files"]))
    for key, entry in report["tflite_models"].items():
        md.append(f"\n## {key}")
        if "error" in entry:
            md.append(f"- FAILED: `{entry['error']}`")
            continue
        md.append(f"- Mapping: {entry['io_mapping']}; size {entry['file_mib']:.2f} MiB")
        for scope in ("synthetic_parity", "real_audio_2s_parity"):
            if scope not in entry: continue
            p = entry[scope]
            md.append(f"- {scope}: vocals_stft SNR={p['vocals_stft']['snr_db']:.1f} dB, max_abs={p['vocals_stft']['max_abs']:.3e}, err_rms={p['vocals_stft']['err_rms_dbfs']:.1f} dBFS; vocal_prob SNR={p['vocal_prob']['snr_db']:.1f} dB")
    md_text = "\n".join(md) + "\n"
    (out_dir / "report.md").write_text(md_text, encoding="utf-8")
    print("== REPORT ==", flush=True)
    print(md_text, flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
