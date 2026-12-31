#!/usr/bin/env python3
"""StarryStream v1 TFLite/XNNPACK POC: onnx2tf flatbuffer_direct conversion probes."""
from __future__ import annotations

import argparse
import hashlib
import itertools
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
VOCAL_PROB_SHAPE = (1, 1, 2)
INPUT_NAMES = ["stft"] + [f"state_{nm}" for nm in STATE_NAMES]
OUTPUT_NAMES = ["vocals_stft", "vocal_prob"] + [f"new_{nm}" for nm in STATE_NAMES]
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
    from ai_edge_litert.interpreter import Interpreter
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


def find_perm(expected: tuple[int, ...], actual: tuple[int, ...]):
    if len(expected) != len(actual):
        return None
    if tuple(expected) == tuple(actual):
        return tuple(range(len(expected)))
    # Prefer the usual onnx2tf 4D channel-last / 3D channel-last permutations.
    for candidate in ((0, 2, 3, 1), (0, 2, 1), (0, 2, 3, 1)):
        if len(candidate) == len(expected) and tuple(expected[i] for i in candidate) == tuple(actual):
            return candidate
    for perm in itertools.permutations(range(len(expected))):
        if tuple(expected[i] for i in perm) == tuple(actual):
            return perm
    return None


def inverse_perm(perm: tuple[int, ...]):
    inv = [0] * len(perm)
    for i, p in enumerate(perm):
        inv[p] = i
    return tuple(inv)


def expected_input_shapes() -> dict[str, tuple[int, ...]]:
    out = {"stft": STFT_SHAPE}
    for nm, sh in zip(STATE_NAMES, STATE_SHAPES):
        out[f"state_{nm}"] = sh
    return out


def expected_output_shapes() -> dict[str, tuple[int, ...]]:
    out = {"vocals_stft": STFT_SHAPE, "vocal_prob": VOCAL_PROB_SHAPE}
    for nm, sh in zip(STATE_NAMES, STATE_SHAPES):
        out[f"new_{nm}"] = sh
    return out


def tflite_maps(interp):
    in_details = interp.get_input_details()
    out_details = interp.get_output_details()

    def norm(name: str) -> str:
        return name.split(":")[0].lower()

    in_roles: dict[str, int] = {}
    used = set()
    for i, d in enumerate(in_details):
        if "stft" in norm(d["name"]):
            in_roles["stft"] = i
            used.add(i)
    states_by_len = sorted(STATE_NAMES, key=len, reverse=True)
    for i, d in enumerate(in_details):
        if i in used:
            continue
        nm = norm(d["name"])
        for s in states_by_len:
            if s in nm:
                in_roles["state_" + s] = i
                used.add(i)
                break

    out_roles: dict[str, int] = {}
    used_out = set()
    roles_by_len = sorted(OUTPUT_NAMES, key=len, reverse=True)
    for i, d in enumerate(out_details):
        nm = norm(d["name"])
        for role in roles_by_len:
            if role in nm:
                out_roles[role] = i
                used_out.add(i)
                break

    in_perm: dict[str, tuple[int, ...]] = {}
    for role, exp_shape in expected_input_shapes().items():
        if role not in in_roles:
            return {"error": f"missing input role {role}; inputs={[(d['name'], tuple(int(x) for x in d['shape'])) for d in in_details]}"}
        det = in_details[in_roles[role]]
        actual = tuple(int(x) for x in det["shape"])
        perm = find_perm(exp_shape, actual)
        if perm is None:
            return {"error": f"input {role}: shape {actual} is not a permutation of {exp_shape}"}
        in_perm[role] = perm

    out_perm_inv: dict[str, tuple[int, ...]] = {}
    for role, exp_shape in expected_output_shapes().items():
        if role not in out_roles:
            return {"error": f"missing output role {role}; outputs={[(d['name'], tuple(int(x) for x in d['shape'])) for d in out_details]}"}
        det = out_details[out_roles[role]]
        actual = tuple(int(x) for x in det["shape"])
        perm = find_perm(exp_shape, actual)
        if perm is None:
            return {"error": f"output {role}: shape {actual} is not a permutation of {exp_shape}; all outputs={[(d['name'], tuple(int(x) for x in d['shape'])) for d in out_details]}"}
        out_perm_inv[role] = inverse_perm(perm)
    out_perm = {role: inverse_perm(inv) for role, inv in out_perm_inv.items()}
    return {"in_roles": in_roles, "out_roles": out_roles, "in_perm": in_perm, "out_perm": out_perm}


def run_tflite_chunks(interp, chunks: list[np.ndarray], maps):
    in_details = interp.get_input_details()
    out_details = interp.get_output_details()
    state = {nm: np.zeros(sh, dtype=np.float32) for nm, sh in zip(STATE_NAMES, STATE_SHAPES)}
    results = []
    for ch in chunks:
        interp.set_tensor(
            in_details[maps["in_roles"]["stft"]]["index"],
            np.ascontiguousarray(np.transpose(ch, maps["in_perm"]["stft"]), dtype=np.float32),
        )
        for nm in STATE_NAMES:
            role = "state_" + nm
            interp.set_tensor(
                in_details[maps["in_roles"][role]]["index"],
                np.ascontiguousarray(np.transpose(state[nm], maps["in_perm"][role]), dtype=np.float32),
            )
        interp.invoke()
        outs = {}
        for role in OUTPUT_NAMES:
            raw = interp.get_tensor(out_details[maps["out_roles"][role]]["index"])
            trans = np.transpose(raw, maps["out_perm"][role])
            exp_shape = expected_output_shapes()[role]
            if tuple(trans.shape) != exp_shape:
                raise RuntimeError(f"output {role} transposed shape {trans.shape} != {exp_shape}")
            outs[role] = np.ascontiguousarray(trans, dtype=np.float32)
        state = {nm: np.array(outs["new_" + nm], copy=True) for nm in STATE_NAMES}
        results.append({"vocals_stft": np.array(outs["vocals_stft"], copy=True), "vocal_prob": np.array(outs["vocal_prob"], copy=True)})
    return results, state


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
        err_rms = float(np.sqrt(e / max(1, n)))
        return {
            "snr_db": float(10.0 * np.log10(max(r, 1e-30) / max(e, 1e-30))),
            "max_abs": mx,
            "err_rms": err_rms,
            "err_rms_dbfs": float(20.0 * np.log10(max(err_rms, 1e-12))),
            "ref_max": max(float(np.max(np.abs(a[key]))) for a in ref_results),
        }
    out = {"vocals_stft": agg("vocals_stft"), "vocal_prob": agg("vocal_prob")}
    out["final_state_max_abs"] = {
        nm: float(np.max(np.abs(ref_states[nm].astype(np.float64) - test_states[nm].astype(np.float64))))
        for nm in STATE_NAMES
    }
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
            "bytes": onnx_path.stat().st_size,
            "sha256": sha256_file(onnx_path),
            "expected_sha256": EXPECTED_ONNX_SHA256,
            "sha_match": sha256_file(onnx_path) == EXPECTED_ONNX_SHA256,
        },
    }
    if not report["input_onnx"]["sha_match"]:
        print("ONNX hash mismatch", file=sys.stderr)
        return 2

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
    print("running ONNX reference...", flush=True)
    onnx_synth, onnx_synth_state = run_onnx_chunks(onnx_path, [synth])
    onnx_real = onnx_real_state = None
    if real_chunks:
        onnx_real, onnx_real_state = run_onnx_chunks(onnx_path, real_chunks)

    # Conversion configurations to test (flatbuffer_direct).
    common = {
        "input_onnx_file_path": str(onnx_path),
        "copy_onnx_input_output_names_to_tflite": True,
        "not_use_onnxsim": True,
        "tflite_backend": "flatbuffer_direct",
    }
    variants = [
        ("keep_layout", {
            "keep_shape_absolutely_input_names": INPUT_NAMES,
            "keep_ncw_or_nchw_or_ncdhw_input_names": INPUT_NAMES,
        }),
        ("keep_layout_suppress", {
            "keep_shape_absolutely_input_names": INPUT_NAMES,
            "keep_ncw_or_nchw_or_ncdhw_input_names": INPUT_NAMES,
            "disable_suppression_flextranspose": True,
            "disable_suppression_flexstridedslice": True,
        }),
        ("interrupt_outputs", {
            "output_names_to_interrupt_model_conversion": OUTPUT_NAMES,
        }),
        ("keep_interrupt", {
            "keep_shape_absolutely_input_names": INPUT_NAMES,
            "output_names_to_interrupt_model_conversion": OUTPUT_NAMES,
        }),
        ("default_onnxsim", {
            "not_use_onnxsim": False,
        }),
    ]
    report["variants"] = {}
    for name, extra in variants:
        vdir = out_dir / "variants" / name
        if vdir.exists():
            shutil.rmtree(vdir)
        vdir.mkdir(parents=True, exist_ok=True)
        print(f"=== variant {name}: {list(extra.keys())} ===", flush=True)
        entry: dict = {"kwargs": list(extra.keys())}
        try:
            t0 = time.perf_counter()
            kwargs = dict(common)
            kwargs.update(extra)
            onnx2tf.convert(output_folder_path=str(vdir), **kwargs)
            entry["convert_seconds"] = time.perf_counter() - t0
        except Exception as err:
            entry["convert_error"] = repr(err)
            entry["trace"] = traceback.format_exc()
            print(f"conversion failed: {err!r}", flush=True)
            report["variants"][name] = entry
            continue
        files = sorted(vdir.rglob("*.tflite"))
        entry["tflite_files"] = [{"name": p.name, "bytes": p.stat().st_size} for p in files]
        # Use the FP32 artifact only for this probe; drop float16 outputs to save space.
        fp32_files = [p for p in files if p.name.endswith("_float32.tflite")]
        if not fp32_files:
            fp32_files = [p for p in files if "float16" not in p.name and "dynamic" not in p.name and "integer" not in p.name]
        for p in files:
            if p not in fp32_files:
                try:
                    p.unlink()
                except OSError:
                    pass
        if not fp32_files:
            entry["error"] = "no FP32 tflite output file found"
            report["variants"][name] = entry
            continue
        model_path = fp32_files[0]
        entry["model"] = model_path.name
        try:
            interp = make_interpreter(model_path, threads=2)
            maps = tflite_maps(interp)
            if "error" in maps:
                entry["shape_error"] = maps["error"]
                print(f"shape error: {maps['error']}", flush=True)
                model_path.unlink()
                report["variants"][name] = entry
                continue
            entry["io_mapping"] = {"in_perm": {k: list(v) for k, v in maps["in_perm"].items()},
                                  "out_perm": {k: list(v) for k, v in maps["out_perm"].items()}}
            syn_out, syn_state = run_tflite_chunks(interp, [synth], maps)
            entry["synthetic_parity"] = compare_chunks(onnx_synth, syn_out, onnx_synth_state, syn_state)
            if real_chunks and onnx_real is not None:
                real_out, real_state = run_tflite_chunks(interp, real_chunks, maps)
                entry["real_audio_2s_parity"] = compare_chunks(onnx_real, real_out, onnx_real_state, real_state)
            print(json.dumps({k: entry[k] for k in ("model", "synthetic_parity", "real_audio_2s_parity") if k in entry}, indent=2), flush=True)
        except Exception as err:
            entry["eval_error"] = repr(err)
            entry["trace"] = traceback.format_exc()
            print(f"evaluation failed: {err!r}", flush=True)
        report["variants"][name] = entry

    (out_dir / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    md = ["# StarryStream v1 TFLite POC (onnx2tf flatbuffer_direct probes)", ""]
    md.append(f"- Env: Python {report['env']['python']}, onnxruntime {report['env']['onnxruntime']}, onnx2tf {report['env']['onnx2tf']}, numpy {report['env']['numpy']}")
    md.append(f"- Input ONNX sha256 match={report['input_onnx']['sha_match']}")
    for name, e in report["variants"].items():
        md.append(f"\n## {name}")
        if "convert_error" in e:
            md.append(f"- convert FAILED: `{e['convert_error']}`")
            continue
        if "shape_error" in e:
            md.append(f"- shape FAILED: `{e['shape_error']}`")
            continue
        if "eval_error" in e:
            md.append(f"- eval FAILED: `{e['eval_error']}`")
            continue
        md.append(f"- model: {e.get('model')} ({e.get('tflite_files')})")
        for scope in ("synthetic_parity", "real_audio_2s_parity"):
            if scope in e:
                p = e[scope]
                md.append(f"- {scope}: vocals_stft SNR={p['vocals_stft']['snr_db']:.1f} dB, max_abs={p['vocals_stft']['max_abs']:.3e}, err_rms={p['vocals_stft']['err_rms_dbfs']:.1f} dBFS; vocal_prob SNR={p['vocal_prob']['snr_db']:.1f} dB")
    md_text = "\n".join(md) + "\n"
    (out_dir / "report.md").write_text(md_text, encoding="utf-8")
    print("== REPORT ==", flush=True)
    print(md_text, flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
