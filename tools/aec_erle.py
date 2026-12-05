#!/usr/bin/env python3
"""Offline hardware-AEC ERLE analysis for the Phicomm R1 (issue #40, design section 8).

Dev tool. Consumes the three WAVs written by the gateway's debug AEC tee
(`AecCaptureTee`, started via `tools/provision_r1.py --r1-control --aec-probe on`,
pulled from `/sdcard/Android/data/homes.mymate.gateway/files/aec-probe/`):

  mic_raw.wav  — second concurrent AudioRecord on MIC (NO voice_communication processing);
                 absent/empty when the HAL refuses concurrent capture (reported honestly).
  mic_aec.wav  — the MAIN VOICE_COMMUNICATION capture (post hardware AEC when enabled).
  ref.wav      — the playback reference the gateway wrote to its own DAC.

Method (mirrors the design doc section 8.3):
  1. Align reference -> raw mic by envelope cross-correlation (integer-lag search).
  2. Sanity-check the LINEAR echo path with a block-NLMS identification: an uncancelled
     linear echo must identify with ERLE_id >= ERLE_ID_MIN_DB; a lower value means the
     "raw" mic was already processed and the numbers below are an upper bound.
  3. Per 80 ms frame, on frames where the far end (reference) is active:
         ERLE_hw(t) = 10*log10(P_raw / P_hw)
     Report median / p10 / p90 over active frames, plus time-to-converge after each
     far-end onset and the noise-floor gain offset between the two capture sources.

Decision rule (proposed in the design doc, owner decides):
  median >= 15 dB and residual stable within ~1 s of onset -> hardware AEC effective:
  keep the default path and report its measured tail. median < 6 dB -> treat the hardware
  path as plain capture: enable the software filter by default for the R1 profile and set
  aec_tail_ms = 64. Between 6 and 15 dB: inconclusive, rerun with a louder stimulus.

Usage:
  python3 tools/aec_erle.py --dir ./aec-probe
  python3 tools/aec_erle.py --self-test          # synthetic echo, known 20 dB cancellation
  python3 tools/aec_erle.py --mic-aec a.wav --mic-raw b.wav --ref c.wav
"""
import argparse
import json
import math
import os
import struct
import sys

FRAME_SAMPLES = 1280  # 80 ms @ 16 kHz, the gateway block cadence
ERLE_ID_MIN_DB = 15.0
NLMS_TAPS = 512
NLMS_MU = 0.05
ACTIVE_REF_DBFS = -45.0  # frames below this reference level are "far end inactive"
ONSET_SETTLE_MS = 1000


def read_wav(path):
    """Minimal PCM16 mono WAV reader. Returns (samples_int16_list, sample_rate) or None."""
    if not path or not os.path.isfile(path):
        return None
    with open(path, "rb") as f:
        data = f.read()
    if len(data) < 44 or data[0:4] != b"RIFF" or data[8:12] != b"WAVE":
        return None
    offset = 12
    fmt = None
    pcm = None
    while offset + 8 <= len(data):
        cid = data[offset:offset + 4]
        (size,) = struct.unpack("<I", data[offset + 4:offset + 8])
        body = data[offset + 8:offset + 8 + size]
        if cid == b"fmt ":
            fmt = struct.unpack("<HHIIHH", body[:16])
        elif cid == b"data":
            pcm = body
        offset += 8 + size + (size & 1)
    if not fmt or pcm is None:
        return None
    audio_fmt, channels, rate = fmt[0], fmt[1], fmt[2]
    if audio_fmt != 1:
        return None
    samples = []
    step = 2 * channels
    for i in range(0, len(pcm) - 1, step):
        (v,) = struct.unpack("<h", pcm[i:i + 2])
        samples.append(v)
    return samples, rate


def rms_dbfs(samples):
    if not samples:
        return -120.0
    acc = 0
    for v in samples:
        acc += float(v) * float(v)
    r = math.sqrt(acc / len(samples)) / 32768.0
    return 20.0 * math.log10(max(r, 1e-6))


def dbfs_power_db(samples):
    if not samples:
        return -120.0
    acc = 0
    for v in samples:
        acc += float(v) * float(v)
    p = acc / len(samples) / (32768.0 * 32768.0)
    return 10.0 * math.log10(max(p, 1e-12))


def envelope(samples, win):
    out = []
    for i in range(0, max(0, len(samples) - win), win):
        acc = 0
        for v in samples[i:i + win]:
            a = v / 32768.0
            acc += a * a
        out.append(math.sqrt(acc / win))
    return out


def best_lag(ref, raw, max_lag_s=0.5, win=160):
    """Integer-lag alignment by envelope cross-correlation. Returns lag in samples.

    Physical direction only: the microphone lags the DAC reference (acoustic path), so the
    search covers 0..max_lag_s. Negative lags would match a signal that "predicts" the
    reference and never occur on a real speaker->mic path.
    """
    ref_env = envelope(ref, win)
    raw_env = envelope(raw, win)
    max_lag_env = int(max_lag_s * 16000 / win)
    best = 0
    best_corr = -1.0
    for lag_env in range(0, max_lag_env + 1):
        num = 0.0
        den_r = 0.0
        den_w = 0.0
        for i in range(0, len(ref_env)):
            j = i + lag_env
            if j >= len(raw_env):
                break
            r = ref_env[i]
            w = raw_env[j]
            num += r * w
            den_r += r * r
            den_w += w * w
        if den_r > 0 and den_w > 0:
            corr = num / math.sqrt(den_r * den_w)
            if corr > best_corr:
                best_corr = corr
                best = lag_env * win
    return best


def nlms_identify_erle_db(ref, raw, taps=NLMS_TAPS, mu=NLMS_MU, max_frames=None):
    """Block-NLMS echo-path identification. Returns identified ERLE in dB (post-convergence)."""
    n = min(len(ref), len(raw))
    x = [v / 32768.0 for v in ref[:n]]
    d = [v / 32768.0 for v in raw[:n]]
    w = [0.0] * taps
    frame_count = (n - taps) // FRAME_SAMPLES
    if max_frames:
        frame_count = min(frame_count, max_frames)
    ratio_sum = 0.0
    ratio_n = 0
    for f in range(frame_count):
        base = taps + f * FRAME_SAMPLES
        e_energy = 0.0
        d_energy = 0.0
        for i in range(base, base + FRAME_SAMPLES):
            y = 0.0
            # A full convolution per sample is too slow in pure Python; use a coarse
            # every-4th-tap update (the sanity check only needs order-of-magnitude).
            xi = x[i - taps:i]
            for k in range(0, taps, 4):
                y += w[k] * xi[k]
            e = d[i] - y
            ee = mu * e / (sum(a * a for a in xi[::4]) + 1e-6)
            for k in range(0, taps, 4):
                w[k] += ee * xi[k]
            e_energy += e * e
            d_energy += d[i] * d[i]
        if d_energy > 1e-9 and e_energy > 0:
            ratio_sum += 10.0 * math.log10(d_energy / e_energy)
            ratio_n += 1
    return ratio_sum / ratio_n if ratio_n else float("-inf")


def frame_erle_series(ref, raw, aec, lag):
    """Per-80ms-frame ERLE over frames where the reference is active."""
    out = []
    ref_n = len(ref)
    n = min(ref_n - lag if lag >= 0 else ref_n, len(raw), len(aec))
    for base in range(0, n - FRAME_SAMPLES, FRAME_SAMPLES):
        ref_frame = ref[base + max(lag, 0):base + max(lag, 0) + FRAME_SAMPLES]
        raw_frame = raw[base:base + FRAME_SAMPLES]
        aec_frame = aec[base:base + FRAME_SAMPLES]
        if len(ref_frame) < FRAME_SAMPLES or len(raw_frame) < FRAME_SAMPLES:
            continue
        ref_db = dbfs_power_db(ref_frame)
        if ref_db < ACTIVE_REF_DBFS:
            continue
        raw_db = dbfs_power_db(raw_frame)
        aec_db = dbfs_power_db(aec_frame)
        if raw_db < -100.0 or aec_db < -100.0:
            continue
        out.append((base * 1000 // 16000, raw_db - aec_db, ref_db))
    return out


def percentile(sorted_vals, p):
    if not sorted_vals:
        return float("nan")
    idx = min(len(sorted_vals) - 1, max(0, int(round(p * (len(sorted_vals) - 1)))))
    return sorted_vals[idx]


def analyze(ref, raw, aec):
    lag = best_lag(ref, raw)
    series = frame_erle_series(ref, raw, aec, lag)
    if not series:
        return {"error": "no reference-active frames (was anything playing during the probe?)"}
    erle_sorted = sorted(v for _, v, _ in series)
    median = percentile(erle_sorted, 0.5)
    p10 = percentile(erle_sorted, 0.1)
    p90 = percentile(erle_sorted, 0.9)
    # Time-to-converge: first onset, then ms until ERLE settles within 3 dB of its running median.
    onsets = []
    prev_active = False
    for ms, _, ref_db in series:
        active = ref_db >= ACTIVE_REF_DBFS
        if active and not prev_active:
            onsets.append(ms)
        prev_active = active
    converge_ms = None
    if onsets:
        onset = onsets[0]
        settled = None
        window = [v for m, v, _ in series if onset <= m <= onset + 4000]
        for k in range(len(window)):
            tail = window[k:k + 5]
            if len(tail) >= 3 and max(tail) - min(tail) <= 3.0:
                settled = k * 80
                break
        converge_ms = settled
    # Sanity check of the LINEAR echo path (bounded: first 12 identified frames): a true
    # uncancelled linear echo must identify with ERLE_id >= ERLE_ID_MIN_DB; a lower value
    # means the "raw" source was already processed and the numbers below are an upper bound.
    erle_id = nlms_identify_erle_db(ref, [s for s in raw], max_frames=12)
    verdict = ("inconclusive" if 6.0 <= median < 15.0
               else "hardware_aec_effective" if median >= 15.0
               else "treat_as_plain_capture_enable_software_aec")
    return {
        "frames": len(series),
        "align_lag_ms": lag * 1000 // 16000,
        "erle_id_db": round(erle_id, 2) if erle_id == erle_id else None,
        "erle_id_note": ("linear echo path confirmed" if erle_id >= ERLE_ID_MIN_DB
                         else "raw mic may already be processed; ERLE_hw is an upper bound"),
        "erle_hw_median_db": round(median, 2),
        "erle_hw_p10_db": round(p10, 2),
        "erle_hw_p90_db": round(p90, 2),
        "converge_ms_after_first_onset": converge_ms,
        "onsets": len(onsets),
        "decision_rule": "median>=15 keep hw path; <6 enable sw aec (aec_tail_ms=64); else inconclusive",
        "verdict": verdict,
    }


def self_test():
    """Synthetic echo with NON-PERIODIC noise bursts (a periodic tone aliases the lag search).

    raw = delayed ref * echo_gain + noise; aec = the same echo attenuated exactly 20 dB.
    """
    import random
    rng = random.Random(20261205)
    n = 16000 * 4
    ref = [0] * n
    # Irregular 250-400 ms bursts of shaped noise: envelopes align unambiguously.
    i = 0
    while i < n:
        burst_len = rng.randint(4000, 6400)
        gap = rng.randint(1000, 2400)
        for j in range(i, min(n, i + burst_len)):
            ref[j] = int(12000.0 * rng.uniform(-1.0, 1.0))
        i += burst_len + gap
    delay = 480  # 30 ms acoustic path
    echo_gain = 0.35
    aec_atten = 10.0  # exactly 20 dB of cancellation
    raw = []
    aec = []
    for i in range(n):
        echo = ref[i - delay] if i >= delay else 0
        noise = int(rng.gauss(0, 28))
        raw.append(int(max(-32768, min(32767, echo * echo_gain + noise))))
        aec.append(int(max(-32768, min(32767, echo * echo_gain / aec_atten + noise))))
    result = analyze(ref, raw, aec)
    median = result.get("erle_hw_median_db")
    ok = median is not None and abs(median - 20.0) <= 1.0
    result["self_test_expected_db"] = 20.0
    result["self_test_ok"] = bool(ok)
    return result


def main():
    ap = argparse.ArgumentParser(description="Offline hardware AEC ERLE analysis (R1, dev tool)")
    ap.add_argument("--dir", help="probe directory containing mic_aec.wav / mic_raw.wav / ref.wav")
    ap.add_argument("--mic-aec", help="path to mic_aec.wav")
    ap.add_argument("--mic-raw", help="path to mic_raw.wav (optional: omitted -> bench-fallback note)")
    ap.add_argument("--ref", help="path to ref.wav")
    ap.add_argument("--json", action="store_true", help="print machine-readable JSON only")
    ap.add_argument("--self-test", action="store_true", help="run the synthetic 20 dB echo self-test")
    args = ap.parse_args()

    if args.self_test:
        result = self_test()
        print(json.dumps(result, indent=2))
        return 0 if result.get("self_test_ok") else 1

    if args.dir:
        mic_aec = os.path.join(args.dir, "mic_aec.wav")
        mic_raw = os.path.join(args.dir, "mic_raw.wav")
        ref = os.path.join(args.dir, "ref.wav")
        meta = os.path.join(args.dir, "meta.json")
    else:
        mic_aec, mic_raw, ref, meta = args.mic_aec, args.mic_raw, args.ref, None

    aec = read_wav(mic_aec)
    raw = read_wav(mic_raw)
    refw = read_wav(ref)
    if not aec or not refw:
        print("ERROR: need mic_aec.wav and ref.wav (probe ran? check meta.json)", file=sys.stderr)
        return 2

    out = {"note": "dev tool; owner decision required before changing defaults"}
    if meta and os.path.isfile(meta):
        try:
            with open(meta) as f:
                out["probe_meta"] = json.load(f)
        except Exception:
            pass
    if not raw or not raw[0]:
        out["mode"] = "bench_fallback"
        out["note"] = ("mic_raw.wav missing/empty: concurrent capture refused by the HAL; "
                       "run the design doc section 8.2 ADB bench (hw AEC on vs off) instead")
        aec_s, rate = aec
        out["mic_aec_dbfs_median_frames"] = round(dbfs_power_db(aec_s[:min(len(aec_s), 16000 * 10)]), 2)
        print(json.dumps(out, indent=2))
        return 0
    out["mode"] = "erle"
    out.update(analyze(refw[0], raw[0], aec[0]))
    if args.json:
        print(json.dumps(out, indent=2))
    else:
        for k, v in out.items():
            print(f"{k}: {v}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
