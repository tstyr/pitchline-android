#!/usr/bin/env python3
"""Compare Pitchline's F0 engines using a local vocadito v3 archive."""
import argparse
import array
import csv
import ctypes as ct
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


def evaluate(library, archive, engine):
    lib = ct.CDLL(library)
    floats = ct.POINTER(ct.c_float)
    lib.estimate.argtypes = [floats, ct.c_int, ct.c_int, ct.c_int, floats]
    lib.estimate.restype = None
    elapsed = audio_seconds = 0.0
    correct = chroma = octave = voiced = voicing = total = 0

    with zipfile.ZipFile(archive) as corpus:
        clips = sorted(name for name in corpus.namelist() if name.startswith("Audio/") and name.endswith(".wav"))
        if len(clips) != 40:
            raise ValueError("Expected the 40 clips in vocadito v3")
        for name in clips:
            with wave.open(corpus.open(name)) as source:
                if source.getsampwidth() != 2 or source.getnchannels() != 1:
                    raise ValueError(f"Expected mono 16-bit PCM in {name}")
                frames, rate = source.getnframes(), source.getframerate()
                short = array.array("h", source.readframes(frames))
                if sys.byteorder != "little":
                    short.byteswap()
            hop = round(rate * 0.012)
            output = (ct.c_float * math.ceil(frames / hop))()
            pcm = (ct.c_float * frames).from_buffer_copy(array.array("f", (value / 32768 for value in short)))
            start = time.perf_counter()
            lib.estimate(pcm, frames, rate, engine, output)
            elapsed += time.perf_counter() - start
            audio_seconds += frames / rate
            labels = f"Annotations/F0/{Path(name).stem}_f0.csv"
            for seconds, reference in csv.reader(corpus.read(labels).decode().splitlines()):
                reference = float(reference)
                index = round(float(seconds) * rate / hop)
                found = output[index] if index < len(output) else 0
                voiced += reference > 0
                total += 1
                voicing += (found > 0) == (reference > 0)
                if found <= 0 or reference <= 0:
                    continue
                cents = 1200 * math.log2(found / reference)
                octaves = round(cents / 1200)
                chroma_hit = abs(cents - octaves * 1200) <= 50
                correct += abs(cents) <= 50
                chroma += chroma_hit
                octave += chroma_hit and octaves != 0

    rss_bytes = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss * (1 if sys.platform == "darwin" else 1024)
    print(f"{['Legacy', 'Fast', 'Viterbi'][engine]} — {len(clips)} clips, {audio_seconds:.1f} s of audio")
    print(f"  RPA {correct / voiced:.2%}, RCA {chroma / voiced:.2%}, octave {octave / voiced:.2%}, "
          f"voicing {voicing / total:.2%}, DSP {elapsed:.2f} s, runner peak RSS {rss_bytes / 1048576:.1f} MiB")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--engine", type=int, choices=range(3), help=argparse.SUPPRESS)
    parser.add_argument("--library", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.engine is not None:
        evaluate(args.library, args.archive, args.engine)
        return

    root = Path(__file__).resolve().parents[1]
    native = root / "app/src/main/cpp"
    with tempfile.TemporaryDirectory() as tmp:
        library = Path(tmp) / "pitch.so"
        subprocess.run([os.environ.get("CXX", "c++"), "-shared", "-fPIC", "-std=c++17", "-O3", f"-I{native}",
                        str(native / "dsp.cpp"), str(root / "scripts/pitch-benchmark.cpp"), "-o", str(library)], check=True)
        for engine in range(3):
            subprocess.run([sys.executable, str(Path(__file__).resolve()), str(args.archive.resolve()),
                            "--engine", str(engine), "--library", str(library)], check=True)


if __name__ == "__main__":
    main()
