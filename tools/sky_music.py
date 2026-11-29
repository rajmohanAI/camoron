#!/usr/bin/env python3
"""Synthesises Sky view's ambient loop: feature/camera/src/main/res/raw/sky_ambient.ogg.

Original music made from scratch here (sine pads, a slow shimmer and a few soft chimes, through
a synthetic reverb), so Camoron owns it outright and carries no third-party licence. Everything is
built modulo the loop length, reverb included, so the end flows straight back into the start.

Needs numpy and ffmpeg (with libvorbis):
    python3 tools/sky_music.py [out.ogg]
"""
import subprocess
import sys
import tempfile
import wave

import numpy as np

RATE = 44_100
CHORD_SECONDS = 16
# A slow, open progression: Dmaj9 – Bm11 – Gmaj7(#11) – Aadd9 (MIDI notes).
CHORDS = [
    [38, 50, 57, 62, 66, 69, 76],
    [35, 47, 54, 62, 66, 69, 73],
    [31, 43, 50, 57, 62, 66, 73],
    [33, 45, 52, 57, 61, 64, 71],
]
# Chime notes from D major pentatonic, high and sparse.
CHIMES = [74, 76, 78, 81, 83, 86, 88]
SEED = 7


def hz(note):
    return 440.0 * 2 ** ((note - 69) / 12)


def main(out_path):
    rng = np.random.default_rng(SEED)
    n = RATE * CHORD_SECONDS * len(CHORDS)
    t = np.arange(n) / RATE
    left = np.zeros(n)
    right = np.zeros(n)

    # Pads: each chord swells in over a few seconds and fades under the next, wrapping round.
    chord_len = RATE * CHORD_SECONDS
    fade = RATE * 6
    for c, chord in enumerate(CHORDS):
        length = chord_len + fade
        env = np.ones(length)
        ramp = 0.5 - 0.5 * np.cos(np.linspace(0, np.pi, fade))
        env[:fade] = ramp
        env[-fade:] = ramp[::-1]
        idx = (c * chord_len - fade // 2 + np.arange(length)) % n
        tt = idx / RATE
        for k, note in enumerate(chord):
            f = hz(note)
            # Two slightly detuned sines and a quiet octave, with a slow tremolo per voice.
            weight = 0.9 if note < 48 else 0.55 / (1 + 0.15 * k)
            tremolo = 1 + 0.25 * np.sin(2 * np.pi * (0.05 + 0.013 * k) * tt + k)
            pan = 0.5 + 0.35 * np.sin(1.7 * k)
            voice = (np.sin(2 * np.pi * f * tt) + 0.6 * np.sin(2 * np.pi * f * 1.003 * tt + k)
                     + 0.12 * np.sin(2 * np.pi * 2 * f * tt)) * weight * tremolo * env
            np.add.at(left, idx, voice * (1 - pan))
            np.add.at(right, idx, voice * pan)

    # A faint airy shimmer: filtered noise breathing slowly.
    noise = rng.standard_normal(n)
    spectrum = np.fft.rfft(noise)
    freqs = np.fft.rfftfreq(n, 1 / RATE)
    spectrum *= np.exp(-((freqs - 5200) / 1800) ** 2)
    air = np.fft.irfft(spectrum, n)
    air /= np.abs(air).max()
    breath = 0.5 + 0.5 * np.sin(2 * np.pi * t / (CHORD_SECONDS * 2))
    left += 0.05 * air * breath
    right += 0.05 * np.roll(air, RATE // 3) * breath

    # Chimes: soft bell tones every few seconds, like a star catching the eye.
    at = 1.5
    while at < n / RATE - 0.5:
        note = rng.choice(CHIMES)
        f = hz(note)
        length = RATE * 5
        tt = np.arange(length) / RATE
        bell = (np.sin(2 * np.pi * f * tt) + 0.3 * np.sin(2 * np.pi * f * 2.76 * tt) * np.exp(-tt * 2)) \
            * np.exp(-tt * 1.1) * (1 - np.exp(-tt * 200)) * 0.22
        idx = (int(at * RATE) + np.arange(length)) % n
        pan = rng.uniform(0.2, 0.8)
        np.add.at(left, idx, bell * (1 - pan))
        np.add.at(right, idx, bell * pan)
        at += rng.uniform(2.5, 6.0)

    # Reverb: a long, dark decaying-noise tail per channel, applied circularly so the loop is seamless.
    tail = RATE * 4
    tt = np.arange(tail) / RATE
    def impulse():
        ir = rng.standard_normal(tail) * np.exp(-tt * 1.4)
        spec = np.fft.rfft(ir)
        spec *= np.exp(-np.fft.rfftfreq(tail, 1 / RATE) / 3500)
        ir = np.fft.irfft(spec, tail)
        padded = np.zeros(n)
        padded[:tail] = ir / np.sqrt((ir ** 2).sum())
        return np.fft.rfft(padded)
    wet_l = np.fft.irfft(np.fft.rfft(left) * impulse(), n)
    wet_r = np.fft.irfft(np.fft.rfft(right) * impulse(), n)
    left = 0.45 * left + 0.9 * wet_l
    right = 0.45 * right + 0.9 * wet_r

    stereo = np.stack([left, right], axis=1)
    stereo *= 0.6 / np.abs(stereo).max()
    pcm = (stereo * 32767).astype(np.int16)

    with tempfile.NamedTemporaryFile(suffix=".wav") as tmp:
        with wave.open(tmp.name, "wb") as w:
            w.setnchannels(2)
            w.setsampwidth(2)
            w.setframerate(RATE)
            w.writeframes(pcm.tobytes())
        subprocess.run(
            ["ffmpeg", "-y", "-loglevel", "error", "-i", tmp.name, "-c:a", "libvorbis", "-q:a", "1",
             "-metadata", "ANDROID_LOOP=true", "-metadata", "TITLE=Camoron Sky", out_path],
            check=True,
        )


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "feature/camera/src/main/res/raw/sky_ambient.ogg")
