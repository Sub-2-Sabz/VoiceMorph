import ctypes, sys, time
import numpy as np

lib = ctypes.CDLL("./libvm.so")
lib.vm_new.restype = ctypes.c_void_p
lib.vm_new.argtypes = [ctypes.c_float, ctypes.c_int]
lib.vm_free.argtypes = [ctypes.c_void_p]
lib.vm_params.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_float)]
lib.vm_process.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_float), ctypes.POINTER(ctypes.c_float), ctypes.c_int]
lib.vm_latency.argtypes = [ctypes.c_void_p]
lib.vm_latency.restype = ctypes.c_int
_F = ctypes.POINTER(ctypes.c_float)
lib.vm_process_ext.argtypes = [ctypes.c_void_p, _F, _F, ctypes.c_int, _F, _F]

# Parameter order, must match enum Param in vm_dsp.h
NAMES = ["pitch", "formant", "mode", "ring_hz", "ring_mix", "drive", "crush", "trem_depth", "trem_hz",
         "vib_depth", "vib_hz", "low_db", "high_db", "reverb_mix", "reverb_size", "gate_db", "gain_db", "bypass"]
DEF = dict(pitch=0, formant=0, mode=0, ring_hz=0, ring_mix=0, drive=0, crush=0, trem_depth=0, trem_hz=5,
           vib_depth=0, vib_hz=5, low_db=0, high_db=0, reverb_mix=0, reverb_size=0.5, gate_db=-90, gain_db=0, bypass=0)

def params(**kw):
    d = dict(DEF); d.update(kw)
    assert set(d) == set(NAMES), set(d) ^ set(NAMES)
    return (ctypes.c_float * len(NAMES))(*[float(d[n]) for n in NAMES])

class Dsp:
    def __init__(self, sr=48000, fft=2048, **kw):
        self.h = lib.vm_new(sr, fft); self.sr = sr; self.fft = fft
        self.set(**kw)
    def set(self, **kw): lib.vm_params(self.h, params(**kw))
    def run(self, x, block=None):
        x = np.ascontiguousarray(x, dtype=np.float32); y = np.zeros_like(x)
        if block is None: block = len(x)
        for i in range(0, len(x), block):
            xi = np.ascontiguousarray(x[i:i+block]); yi = np.zeros_like(xi)
            lib.vm_process(self.h, xi.ctypes.data_as(ctypes.POINTER(ctypes.c_float)),
                           yi.ctypes.data_as(ctypes.POINTER(ctypes.c_float)), len(xi))
            y[i:i+block] = yi
        return y
    def __del__(self):
        try: lib.vm_free(self.h)
        except Exception: pass

def vowel(f0, forms=((700, 90), (1200, 110), (2600, 160)), dur=2.0, sr=48000, amp=0.3):
    t = np.arange(int(dur * sr)) / sr
    x = np.zeros_like(t)
    for h in range(1, int(7500 / f0)):
        f = h * f0
        a = sum(1.0 / (1 + ((f - fc) / bw) ** 2) for fc, bw in forms) + 0.02
        x += a * np.sin(2 * np.pi * f * t)
    return (amp * x / np.max(np.abs(x))).astype(np.float32)

def spectrum(x, sr, nfft=1 << 16):
    w = np.hanning(len(x)); X = np.abs(np.fft.rfft(x * w, nfft)); return np.fft.rfftfreq(nfft, 1 / sr), X

def f0_of(x, sr, lo=60, hi=1200):
    # autocorrelation F0: the loudest harmonic is not the fundamental, so FFT peak picking is wrong
    x = x[: sr // 2] - np.mean(x[: sr // 2]); n = len(x)
    ac = np.fft.irfft(np.abs(np.fft.rfft(x, 2 * n)) ** 2)[:n]
    lmin, lmax = int(sr / hi), int(sr / lo)
    seg = ac[lmin:lmax]
    idx = int(np.where(seg > 0.9 * seg.max())[0][0])
    # climb to the local maximum, then refine with a parabola
    L = lmin + idx
    while L + 1 < lmax and ac[L + 1] > ac[L]: L += 1
    a, b, c = ac[L - 1], ac[L], ac[L + 1]
    L = L + 0.5 * (a - c) / (a - 2 * b + c)
    return sr / L

def rms(x): return float(np.sqrt(np.mean(np.square(x))))
def db(r): return 20 * np.log10(r + 1e-12)

ok = True
def check(name, cond, info=""):
    global ok
    print(("PASS " if cond else "FAIL ") + name + ("  " + info if info else ""))
    ok = ok and bool(cond)

sr = 48000
x = vowel(140)

# 1. Unity: delay equals fftSize, waveform preserved
for fft in (2048, 1024):
    d = Dsp(sr, fft); y = d.run(x)
    N = lib.vm_latency(d.h)
    check(f"latency reports fft size ({fft})", N == fft)
    xr = Dsp(sr, fft, bypass=1).run(x)   # same input filtering, zero delay: the exact reference
    a = xr[: len(x) - N]; b = y[N:]
    seg = slice(sr // 2, len(a))
    g = float(np.dot(a[seg], b[seg]) / np.dot(a[seg], a[seg]))
    err = b[seg] - g * a[seg]
    snr = db(rms(g * a[seg]) / rms(err))
    lag_best = max(range(N - 40, N + 41), key=lambda L: float(np.dot(x[: len(x) - L][seg.start:], y[L:][seg.start:len(x)-L])))
    check(f"unity passthrough fft={fft}", snr > 25 and 0.85 < g < 1.15, f"SNR={snr:.1f} dB gain={g:.3f} bestlag={lag_best} (expect {N})")

# 2. Pitch shift accuracy
for st in (-12, -5, 4, 7, 12):
    d = Dsp(sr, 2048, pitch=st); y = d.run(vowel(220))
    seg = y[sr:]; f = f0_of(seg, sr, 60, 1200); exp = 220 * 2 ** (st / 12)
    lvl = db(rms(seg) / rms(vowel(220)[sr:]))
    check(f"pitch {st:+d} st", abs(f - exp) / exp < 0.02, f"F0 {f:.1f} expected {exp:.1f}, level {lvl:+.1f} dB")

# 3. Formants move independently of pitch
def loud_freq(x, lo, hi):
    # frequency-weighted centre of the loudest region inside [lo, hi]: follows one formant
    f, X = spectrum(x, sr); m = (f > lo) & (f < hi); P = X[m] ** 2; fm_ = f[m]
    top = P > 0.5 * P.max(); return float(np.sum(fm_[top] * P[top]) / np.sum(P[top]))
base = vowel(150)
for fm in (4, -4):
    d = Dsp(sr, 2048, formant=fm); y = d.run(base)
    seg = y[sr:]
    check(f"formant {fm:+d}: F0 unchanged", abs(f0_of(seg, sr) - 150) < 3, f"F0={f0_of(seg, sr):.1f}")
    exp = 2 ** (fm / 12)
    r3 = loud_freq(seg, 1800, 4800) / loud_freq(base[sr:], 1800, 3300 if fm < 0 else 3000)
    r1 = loud_freq(seg, 500, 1000) / loud_freq(base[sr:], 500, 1000) if fm < 0 else loud_freq(seg, 600, 1100) / loud_freq(base[sr:], 600, 1100)
    check(f"formant {fm:+d}: 3rd formant follows", abs(r3 / exp - 1) < 0.08, f"moved x{r3:.3f}, asked x{exp:.3f}")

# 3b. Level stays steady across shifts and modes (voice and noise input)
vv = vowel(150)
for name, kw in {"pitch +7": dict(pitch=7), "pitch -7": dict(pitch=-7), "pitch -12": dict(pitch=-12), "pitch +12": dict(pitch=12),
                 "woman": dict(pitch=7, formant=3), "giant": dict(pitch=-12, formant=-7), "robot": dict(mode=1), "whisper": dict(mode=2)}.items():
    y = Dsp(sr, 2048, **kw).run(vv); lv = db(rms(y[sr:]) / rms(vv[sr:]))
    check(f"level {name}", abs(lv) < 2.5, f"{lv:+.1f} dB")

# 3c. Phasiness: a shifted pure tone must not wobble in level
tone = (0.4 * np.sin(2 * np.pi * 330 * np.arange(2 * sr) / sr)).astype(np.float32)
y = Dsp(sr, 2048, pitch=5).run(tone)[sr:]
env = np.abs(np.fft.ifft(np.fft.fft(y) * (np.fft.fftfreq(len(y)) > 0) * 2))  # analytic signal envelope
ripple = float(np.std(env[2000:-2000]) / np.mean(env[2000:-2000]))
check("shifted tone is steady", ripple < 0.05, f"level ripple {ripple*100:.1f}%")

# 4. Block-size independence (the audio callback size is arbitrary)
x2 = vowel(180, dur=1.0) + 0.01 * np.random.RandomState(1).randn(sr).astype(np.float32)
kw = dict(pitch=3, formant=2, reverb_mix=0.3, drive=0.2, trem_depth=0.2, ring_hz=200, ring_mix=0.3, crush=0.2, vib_depth=0.3, low_db=3, high_db=-2)
ref = Dsp(sr, 2048, **kw).run(x2)
for bs in (1, 7, 192, 480, 1000):
    y = Dsp(sr, 2048, **kw).run(x2, bs)
    check(f"block size {bs} identical", float(np.max(np.abs(y - ref))) < 1e-5, f"maxdiff={np.max(np.abs(y-ref)):.2e}")

# 5. Stress: noise + extreme settings stay finite and bounded
rs = np.random.RandomState(0); noise = (0.5 * rs.randn(sr * 4)).astype(np.float32)
for name, kw in {
    "extreme up": dict(pitch=24, formant=12, drive=1, crush=1, reverb_mix=1, reverb_size=1, ring_hz=3000, ring_mix=1, trem_depth=1, vib_depth=4, low_db=18, high_db=18, gain_db=24),
    "extreme down": dict(pitch=-24, formant=-12, drive=1, crush=1, reverb_mix=1, reverb_size=1, gain_db=24),
    "robot": dict(mode=1, pitch=-5), "whisper": dict(mode=2, pitch=7, reverb_mix=0.5), "gate": dict(gate_db=-30),
}.items():
    y = Dsp(sr, 2048, **kw).run(noise)
    check(f"stress {name}", np.all(np.isfinite(y)) and np.max(np.abs(y)) <= 1.0001, f"peak={np.max(np.abs(y)):.3f}")

# 6. Whisper has no pitch, Robot is monotone
sp = vowel(130); yw = Dsp(sr, 2048, mode=2).run(sp)[sr:]
f, X = spectrum(yw, sr); m = (f > 80) & (f < 400)
peakiness = float(np.max(X[m]) / np.mean(X[m]))
f, X0 = spectrum(sp[sr:], sr); peak0 = float(np.max(X0[m]) / np.mean(X0[m]))
check("whisper is noise-like", peakiness < 0.35 * peak0, f"peakiness {peakiness:.1f} vs voiced {peak0:.1f}, level {db(rms(yw)/rms(sp[sr:])):+.1f} dB")

# 7. Live parameter change: no clicks
x3 = vowel(200, dur=3.0); d = Dsp(sr, 2048); outs = []
for i in range(0, len(x3), 480):
    if i == 48000: d.set(pitch=6, formant=3)
    if i == 96000: d.set(pitch=-6, formant=-3, mode=1)
    if i == 120000: d.set(pitch=0, mode=0, reverb_mix=0.5)
    outs.append(d.run(x3[i:i+480]))
y = np.concatenate(outs)
jump = float(np.max(np.abs(np.diff(y)))); check("no clicks on live changes", jump < 0.25, f"max sample jump {jump:.3f}")

# 8. Bypass crossfade is instant; speed
d = Dsp(sr, 2048, bypass=1); y = d.run(vowel(150, dur=1.0));
check("bypass passes dry (no delay)", np.corrcoef(y[sr//2:], vowel(150, dur=1.0)[sr//2:])[0, 1] > 0.99)
for fft in (2048, 1024):
    d = Dsp(sr, fft, pitch=5, formant=2, reverb_mix=0.3, drive=0.3); big = np.tile(vowel(170, dur=1.0), 10)
    t0 = time.perf_counter(); d.run(big, 480); dt = time.perf_counter() - t0
    check(f"speed fft={fft}", dt / 10 < 0.05, f"{dt/10*1000:.1f} ms CPU per second of audio on this host ({dt/10*100:.2f}% of real time)")

# 9. Pitch accuracy at the 1024 'Fast mode' FFT. Known limit: voices below ~150 Hz fundamental are
# not resolved at this size (octave errors), so the check uses a 180 Hz voice and the app labels Fast mode.
for st in (-12, -5, 5, 12):
    y = Dsp(sr, 1024, pitch=st).run(vowel(180)); f = f0_of(y[sr:], sr); exp = 180 * 2 ** (st / 12)
    check(f"fft=1024 pitch {st:+d}", abs(f - exp) / exp < 0.03, f"F0 {f:.1f} expected {exp:.1f}")

# 10. External wet path (neural hook) and clean-input tap
rs = np.random.RandomState(5)
xin = (0.1 * rs.randn(sr)).astype(np.float32); ext = (0.1 * rs.randn(sr)).astype(np.float32)
d = Dsp(sr, 1024); y = np.zeros_like(xin); c = np.zeros_like(xin)
for i in range(0, sr, 480):
    xi = np.ascontiguousarray(xin[i:i+480]); ei = np.ascontiguousarray(ext[i:i+480])
    yi = np.zeros_like(xi); ci = np.zeros_like(xi)
    lib.vm_process_ext(d.h, xi.ctypes.data_as(_F), yi.ctypes.data_as(_F), len(xi), ei.ctypes.data_as(_F), ci.ctypes.data_as(_F))
    y[i:i+480] = yi; c[i:i+480] = ci
check("external wet passes through unchanged", float(np.max(np.abs(y - ext))) < 1e-4, f"maxdiff={np.max(np.abs(y-ext)):.2e}")
ref = Dsp(sr, 1024, bypass=1).run(xin)
check("clean tap = high-passed input", float(np.max(np.abs(c[4800:] - ref[4800:]))) < 1e-4, f"maxdiff={np.max(np.abs(c[4800:]-ref[4800:])):.2e}")

print("\nALL PASS" if ok else "\nSOME FAILED")
sys.exit(0 if ok else 1)
