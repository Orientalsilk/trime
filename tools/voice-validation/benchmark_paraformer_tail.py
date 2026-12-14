#!/usr/bin/env python3
"""Reproduce the current Trime Paraformer stop/flush path on one reference utterance."""
from __future__ import annotations
import argparse, re, time
from pathlib import Path
import numpy as np
import soundfile as sf
import sherpa_onnx

SR = 16000
REFERENCE = "开放时间早上9点至下午5点"
PRE_FLUSH_SILENCE_MS = (0, 100, 200, 400)
FLUSH_MS = (300, 500, 700, 900, 1200)

def normalize(value: str) -> str:
    digit_map = str.maketrans({"零":"0","〇":"0","一":"1","二":"2","两":"2","三":"3","四":"4","五":"5","六":"6","七":"7","八":"8","九":"9"})
    return re.sub(r"[^\w]", "", value.translate(digit_map), flags=re.UNICODE).replace("_", "")

def edit_distance(a: str, b: str) -> int:
    previous = list(range(len(b) + 1))
    for i, left in enumerate(a, 1):
        current = [i]
        for j, right in enumerate(b, 1):
            current.append(min(current[-1] + 1, previous[j] + 1, previous[j - 1] + (left != right)))
        previous = current
    return previous[-1]

def make_recognizer(model_dir: Path):
    return sherpa_onnx.OnlineRecognizer.from_paraformer(
        tokens=str(model_dir / "tokens.txt"),
        encoder=str(model_dir / "encoder.int8.onnx"),
        decoder=str(model_dir / "decoder.int8.onnx"),
        num_threads=4,
        sample_rate=SR,
        feature_dim=80,
        enable_endpoint_detection=True,
        rule1_min_trailing_silence=1.8,
        rule2_min_trailing_silence=0.7,
        rule3_min_utterance_length=20.0,
        provider="cpu",
    )

def decode_case(model_dir: Path, audio: np.ndarray, pre_flush_silence_ms: int, flush_ms: int):
    rec = make_recognizer(model_dir)
    stream = rec.create_stream()
    chunk = SR // 10  # current app reads 100 ms at a time
    last_shown = ""

    def feed(samples: np.ndarray):
        nonlocal last_shown
        stream.accept_waveform(SR, samples)
        while rec.is_ready(stream):
            rec.decode_stream(stream)
        partial = rec.get_result(stream).strip()
        if partial:
            last_shown = partial

    for start in range(0, len(audio), chunk):
        feed(audio[start:start + chunk])

    # This is synthetic silence only, not captured speech from AudioRecord's queue.
    pre_flush_silence = np.zeros(SR * pre_flush_silence_ms // 1000, dtype=np.float32)
    for start in range(0, len(pre_flush_silence), chunk):
        feed(pre_flush_silence[start:start + chunk])

    # Match SherpaVoice.kt: one synthetic silence block, then input_finished().
    flush = np.zeros(SR * flush_ms // 1000, dtype=np.float32)
    started = time.perf_counter()
    stream.accept_waveform(SR, flush)
    stream.input_finished()
    while rec.is_ready(stream):
        rec.decode_stream(stream)
    flush_seconds = time.perf_counter() - started
    final_text = rec.get_result(stream).strip()
    ref = normalize(REFERENCE)
    final_norm = normalize(final_text)
    shown_norm = normalize(last_shown)
    # Check whether the app could preserve a longer partial that the final result drops.
    preserved_text = last_shown if shown_norm.startswith(final_norm) and len(shown_norm) > len(final_norm) else final_text
    hyp = normalize(preserved_text)
    cer = edit_distance(ref, hyp) / max(1, len(ref))
    return last_shown, final_text, preserved_text, cer, bool(hyp and hyp.endswith(ref[-1])), flush_seconds

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--wav", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    audio, sr = sf.read(str(args.wav), dtype="float32", always_2d=True)
    if sr != SR:
        raise ValueError(f"Expected {SR} Hz, got {sr}")
    audio = audio.mean(axis=1)
    rows = []
    for pre_flush_silence_ms in PRE_FLUSH_SILENCE_MS:
        for flush_ms in FLUSH_MS:
            last_shown, final_text, preserved_text, cer, last_ok, flush_seconds = decode_case(args.model_dir, audio, pre_flush_silence_ms, flush_ms)
            rows.append((pre_flush_silence_ms, flush_ms, cer, last_ok, flush_seconds, last_shown, final_text, preserved_text))

    lines = [
        "# Current Paraformer final-character flush test", "",
        "- Runtime: sherpa-onnx 1.13.8, Linux x86_64 CPU (not an Android phone test).",
        "- Uses the same Paraformer INT8 model files and 100 ms audio chunks as Trime.",
        "- Copies the current recognizer endpoint thresholds and finalization order.",
        "- Pre-flush silence is synthetic zero audio only; it does NOT simulate queued speech samples in Android AudioRecord.",
        "- Flush duration varies the synthetic silence that Trime feeds immediately before inputFinished().",
        "- Single reference utterance: useful for checking this exact finalization edge case, not a general accuracy claim.",
        "",
        "| Extra pre-flush silence | Synthetic final flush | CER after preserving longer partial | Last character | Flush processing time | Last partial before flush | Final decoder result | Text kept by prefix rule |",
        "|---:|---:|---:|:---:|---:|---|---|---|",
    ]
    for tail, flush, cer, ok, spent, partial, final, kept in rows:
        lines.append(f"| {tail} ms | {flush} ms | {cer:.3f} | {'OK' if ok else 'MISSING'} | {spent*1000:.1f} ms | {partial} | {final} | {kept} |")
    lines += ["", "## Current app setting", "", "The app injects 500 ms of synthetic silence before inputFinished(). This test only checks whether adding more synthetic silence helps the same prerecorded clip; it does not reproduce microphone queue behavior. The separate Android code change drains pending AudioRecord samples at stop time."]
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text("\n".join(lines), encoding="utf-8")
    print("\n".join(lines))

if __name__ == "__main__":
    main()
