#!/usr/bin/env python3
"""Compare the legacy editor, previous RMVPE, and current tracker on matched audio (NumPy + ONNX Runtime)."""
import argparse
import csv
import ctypes
import json
import math
import os
from pathlib import Path
import resource
import subprocess
import sys
import tempfile
import time
import wave
import zipfile

import numpy as np
import onnxruntime as ort

BINS = 360
HOP = 160
PCM = np.ctypeslib.ndpointer(dtype=np.float32, flags="C_CONTIGUOUS")


def cases(archive, long_seconds):
    with zipfile.ZipFile(archive) as corpus:
        clips = sorted(name for name in corpus.namelist() if name.startswith("Audio/") and name.endswith(".wav"))
        if len(clips) != 40:
            raise ValueError("Expected the 40 clips in vocadito v3")
        for name in clips:
            with wave.open(corpus.open(name)) as source:
                assert source.getnchannels() == 1 and source.getsampwidth() == 2
                audio = np.frombuffer(source.readframes(source.getnframes()), dtype="<i2").astype(np.float32) / 32768
                rate = source.getframerate()
            label = f"Annotations/F0/{Path(name).stem}_f0.csv"
            ref = np.loadtxt(corpus.open(label), delimiter=",")
            yield "vocadito", audio, rate, ref
    # A known vocal contour with weak fundamental, vibrato, scoop, fall, jump, breath and silence.
    t = np.arange(7 * 16000) / 16000
    rng = np.random.default_rng(7329)
    f0 = np.select([t < .4, t < 1.5, t < 2.4, t < 3, t < 4.3, t < 4.75, t < 5.85, t < 6.5],
                   [0, 85, 112 * 2 ** (0.04 * np.sin(2 * np.pi * 5.7 * t)),
                    210 * 2 ** ((t - 3) * .75), 420 * 2 ** (0.032 * np.sin(2 * np.pi * 6 * t)),
                    0, 620, 620 * 2 ** (-(t - 5.85) * .95)], 0)
    phase = np.cumsum(f0) * 2 * np.pi / 16000
    voiced = np.sin(phase) * np.where(t < 1.5, .09, .48) + .45 * np.sin(2 * phase) + .27 * np.sin(3 * phase)
    breath = .009 * np.diff(rng.normal(size=t.size + 1))
    audio = np.where(f0 > 0, voiced * np.where(t < 5, .23, .012), np.where(t < .15, 0, breath))
    ref = np.column_stack((t[::HOP], f0[::HOP]))
    accompaniment = (.032 * np.sin(2 * np.pi * 146.83 * t) + .020 * np.sin(2 * np.pi * 196 * t) +
                     .009 * np.sin(2 * np.pi * 246.94 * t))
    tail = np.r_[np.zeros(1120), audio[:-1120]] * .20
    yield "synthetic_clean", audio.astype(np.float32), 16000, ref
    yield "synthetic_mixed", (audio + tail + accompaniment).astype(np.float32), 16000, ref
    if long_seconds:
        samples = long_seconds * 16000
        long_audio = np.resize(audio.astype(np.float32), samples)
        long_ref = np.column_stack((np.arange(samples // HOP) / 100, np.resize(f0[::HOP], samples // HOP)))
        yield "synthetic_long", long_audio, 16000, long_ref


def previous(session, pcm, rate, frames):
    hop = math.floor(rate * .012 + .5)
    count = (frames + hop - 1) // hop
    pitches = np.zeros(count)
    chunk = math.floor(2 * rate / hop + .5)
    for first in range(0, count, chunk):
        end = min(first + chunk, count)
        origin = math.floor(max(0, first * hop / rate - .48) * 100) * HOP
        last = math.floor(min(frames / rate, end * hop / rate + .48) * 16000 + .5)
        scores = infer(session, pcm, origin, last)
        at = np.floor((np.arange(first, end) * (hop / rate * 16000) - origin) / HOP + .5).astype(int)
        scores = scores[np.minimum(at, len(scores) - 1)]
        peaks = scores.argmax(axis=1)
        bins = np.clip(peaks[:, None] + np.arange(-4, 5), 0, BINS - 1)
        weights = np.take_along_axis(scores, bins, 1)
        cents = 1997.3794084376191 + 20 * np.sum(weights * bins, axis=1) / np.maximum(weights.sum(axis=1), 1e-12)
        pitches[first:end] = np.where(scores.max(axis=1) >= .35, 10 * np.exp2(cents / 1200), 0)
    return pitches, hop / rate


def infer(session, pcm, origin, last):
    audio = pcm[origin:last]
    if len(audio) < 1024:
        audio = np.pad(audio, (0, 1024 - len(audio)))
    return session.run(None, {"audio": audio[None]})[0][0]


def tracked(lib, session, pcm, rate, audio, strict, isolated):
    count = (len(pcm) + HOP - 1) // HOP
    hop = math.floor(rate / 100 + .5)
    starts = np.arange(0, len(audio), hop)
    squares = np.add.reduceat(audio ** 2, starts)
    rms = np.sqrt(squares / np.diff(np.r_[starts, len(audio)])).astype(np.float32)
    context = 64 if strict else 48
    output = np.zeros(count, dtype=np.float32)
    earlier = np.empty((0, BINS), dtype=np.float32)
    for first in range(0, count, 200):
        end = min(first + 200, count)
        left, right = max(0, first - 12), min(count, end + 12)
        origin = max(0, first - context)
        last = min(len(pcm), (end + context) * HOP)
        block = pcm[origin * HOP:last]
        if len(block) < 1024:
            block = np.pad(block, (0, 1024 - len(block)))
        scores = session.run(None, {"audio": block[None]})[0][0][left - origin:right - origin]
        at = np.floor(np.arange(left, right) * rate / (100 * hop) + .5).astype(int)
        envelope = rms[np.minimum(at, len(rms) - 1)]
        pitches = np.empty(right - left, dtype=np.float32)
        pointer = block.ctypes.data_as(ctypes.c_void_p)
        lib.rmvpe_track(scores, earlier, len(earlier), envelope, len(pitches), strict, pitches,
                        pointer, len(block), (left - origin) * HOP, isolated)
        output[first:end] = pitches[first - left:end - left]
        if end < count:
            earlier = scores[end - 12 - left:]
    return output, .010


class Metrics:
    def __init__(self):
        self.seconds = self.elapsed = 0
        self.voiced = self.unvoiced = self.recall = self.false_alarm = 0
        self.pitch = self.chroma = self.octave = self.spikes = 0
        self.cent = []

    def add(self, ref, f0, interval, seconds, elapsed):
        self.seconds += seconds
        self.elapsed += elapsed
        at = np.floor(ref[:, 0] / interval + .5).astype(int)
        expected = ref[:, 1]
        measured = f0[np.minimum(at, len(f0) - 1)]
        voiced, found = expected > 0, measured > 0
        both = voiced & found
        self.voiced += voiced.sum()
        self.unvoiced += (~voiced).sum()
        self.recall += both.sum()
        self.false_alarm += (~voiced & found).sum()
        cents = 1200 * np.log2(measured[both] / expected[both])
        folds = np.rint(cents / 1200)
        chroma = np.abs(cents - folds * 1200) <= 50
        self.cent.extend(np.abs(cents))
        self.pitch += (np.abs(cents) <= 50).sum()
        self.chroma += chroma.sum()
        self.octave += (chroma & (folds != 0)).sum()
        predicted = 1200 * np.log2(np.maximum(measured, 1e-10))
        actual = 1200 * np.log2(np.maximum(expected, 1e-10))
        isolated = ((np.abs(predicted[1:-1] - predicted[:-2]) >= 300) &
                    (np.abs(predicted[1:-1] - predicted[2:]) >= 300) &
                    (np.abs(predicted[:-2] - predicted[2:]) <= 90))
        eligible = (both[:-2] & both[1:-1] & both[2:] & (np.abs(actual[1:-1] - actual[:-2]) <= 90) &
                    (np.abs(actual[1:-1] - actual[2:]) <= 90))
        self.spikes += (isolated & eligible).sum()

    def result(self):
        return dict(seconds=round(self.seconds, 2), time_s=round(self.elapsed, 3), rtf=round(self.elapsed / self.seconds, 4),
                    rpa=100 * self.pitch / self.voiced, rca=100 * self.chroma / self.voiced,
                    overall=100 * (self.pitch + self.unvoiced - self.false_alarm) / (self.voiced + self.unvoiced),
                    voicing_recall=100 * self.recall / self.voiced, false_alarm=100 * self.false_alarm / self.unvoiced,
                    octave=100 * self.octave / self.voiced, spike_rate=100 * self.spikes / self.voiced,
                    spikes=int(self.spikes), median_cents=float(np.median(self.cent)), mae_cents=float(np.mean(self.cent)))


def run(args):
    lib = ctypes.CDLL(args.library)
    lib.estimate.argtypes = [PCM, ctypes.c_int, ctypes.c_int, ctypes.c_int, PCM]
    lib.rmvpe_resample.argtypes = [PCM, ctypes.c_int, ctypes.c_int, ctypes.c_int, PCM]
    lib.rmvpe_track.argtypes = [PCM, PCM, ctypes.c_int, PCM, ctypes.c_int, ctypes.c_bool, PCM,
                                ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_bool]
    for name in ["estimate", "rmvpe_resample", "rmvpe_track"]:
        getattr(lib, name).restype = None
    started = time.perf_counter()
    session = None
    if args.engine not in ("yin", "legacy"):
        options = ort.SessionOptions()
        options.intra_op_num_threads = args.threads
        options.inter_op_num_threads = 1
        options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
        options.enable_cpu_mem_arena = False
        options.enable_mem_pattern = False
        options.add_session_config_entry("session.intra_op.allow_spinning", "0")
        session = ort.InferenceSession(args.model, options, providers=["CPUExecutionProvider"])
    init_seconds = time.perf_counter() - started
    outputs = {}
    for name, audio, rate, ref in cases(args.archive, args.long_seconds):
        now = time.perf_counter()
        if session is None:
            hop = math.floor(rate * .012 + .5)
            estimate = np.empty(math.ceil(len(audio) / hop), dtype=np.float32)
            lib.estimate(audio, len(audio), rate, 2 if args.engine == "yin" else 0, estimate)
            interval = hop / rate
        else:
            pcm = audio
            if rate != 16000:
                pcm = np.empty(math.ceil(len(audio) * 16000 / rate), dtype=np.float32)
                lib.rmvpe_resample(audio, len(audio), rate, len(pcm), pcm)
            if args.engine == "previous":
                estimate, interval = previous(session, pcm, rate, len(audio))
            else:
                estimate, interval = tracked(lib, session, pcm, rate, audio, args.engine.startswith("strict"),
                                             args.engine.endswith("_solo") and name != "synthetic_mixed")
        outputs.setdefault(name, Metrics()).add(ref, estimate, interval, len(audio) / rate, time.perf_counter() - now)
    rss = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / (1048576 if sys.platform == "darwin" else 1024)
    print(json.dumps(dict(engine=args.engine, ort=ort.__version__, threads=args.threads, init_s=round(init_seconds, 3),
                          peak_rss_mib=round(rss, 1), results={key: value.result() for key, value in outputs.items()})), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive")
    parser.add_argument("model")
    engines = ["legacy", "yin", "previous", "current", "strict", "current_solo", "strict_solo"]
    parser.add_argument("--engines", nargs="+", default=engines, choices=engines)
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--long-seconds", type=int, default=310)
    parser.add_argument("--engine", help=argparse.SUPPRESS)
    parser.add_argument("--library", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.engine:
        run(args)
        return
    root = Path(__file__).resolve().parents[1]
    native = root / "app/src/main/cpp"
    with tempfile.TemporaryDirectory() as tmp:
        library = str(Path(tmp) / "pitch.so")
        subprocess.run([os.environ.get("CXX", "c++"), "-std=c++17", "-O3", "-shared", "-fPIC", f"-I{native}",
                        str(native / "dsp.cpp"), str(root / "scripts/pitch-benchmark.cpp"), "-o", library], check=True)
        for engine in args.engines:
            subprocess.run([sys.executable, __file__, args.archive, args.model, "--engine", engine,
                            "--library", library, "--threads", str(args.threads), "--long-seconds", str(args.long_seconds)], check=True)


if __name__ == "__main__":
    main()
