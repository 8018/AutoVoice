"""Prepare speaker stimuli for the PHB110 iFlytek acoustic device tests."""

import argparse
import wave
from array import array
from pathlib import Path


def read_mono(path: Path) -> array:
    with wave.open(str(path), "rb") as source:
        if (source.getnchannels(), source.getsampwidth(), source.getframerate()) != (1, 2, 16000):
            raise ValueError(f"{path}: expected mono, 16-bit PCM at 16000 Hz")
        frames = source.readframes(source.getnframes())
        if not frames or len(frames) != source.getnframes() * 2:
            raise ValueError(f"{path}: empty or truncated PCM")
    return array("h", frames)


def write_stimulus(path: Path, samples: array) -> None:
    silence = array("h", [0]) * 8000  # 500 ms at each end
    padded = silence + samples + silence
    stereo = array("h", [0]) * (2 * len(padded))
    stereo[1::2] = padded
    with wave.open(str(path), "wb") as target:
        target.setparams((2, 2, 16000, 0, "NONE", "not compressed"))
        target.writeframes(stereo.tobytes())


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wake", type=Path)
    parser.add_argument("command", type=Path)
    parser.add_argument("output_dir", type=Path)
    args = parser.parse_args()
    wake_out = args.output_dir / "wake.wav"
    command_out = args.output_dir / "command.wav"
    inputs = {args.wake.resolve(), args.command.resolve()}
    if any(path.resolve() in inputs for path in (wake_out, command_out)):
        parser.error("choose an output directory separate from the input files")
    wake = read_mono(args.wake)
    command = read_mono(args.command)
    args.output_dir.mkdir(parents=True, exist_ok=True)
    write_stimulus(wake_out, wake)
    write_stimulus(command_out, command)


if __name__ == "__main__":
    main()
