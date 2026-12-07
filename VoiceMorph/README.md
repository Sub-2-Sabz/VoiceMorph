# VoiceMorph

Live voice changer for Android. Kotlin UI with no UI libraries, a C++ audio engine on Oboe, and an optional neural build.

## Read this first: Discord on the same phone

Android lets only one app capture the microphone at a time. If Discord runs on the same phone, it gets the mic and VoiceMorph gets silence (or the other way round). Without root, no app can fix that.

So the setup is: **VoiceMorph on this phone, Discord on another device** (your PC or a second phone), and the changed voice travels between them:

1. Cable or USB audio from this phone into the other device's mic or line-in (best quality, no feedback).
2. Bluetooth output (pick "Bluetooth" in the app). It adds some delay.
3. The phone speaker held close to the other device's mic. Turn on "Echo guard".

## Build

Push to GitHub. The workflow in `.github/workflows/build.yml` runs the DSP tests, then builds two APKs and uploads them as artifacts:

| APK | What | Size |
|---|---|---|
| `VoiceMorph-lite` | DSP voices only | small |
| `VoiceMorph-neural` | same plus ONNX Runtime for neural packs | larger |

Local build: `gradle :app:assembleLiteRelease` (Gradle 8.10, JDK 17, Android SDK + NDK).

## How the voice is changed

`app/src/main/cpp/vm_dsp.h` is a self-contained DSP core:

high-pass, noise gate, then a phase vocoder that **splits each frame into the vocal-tract envelope and the pitch excitation**. Pitch and "voice size" (formant) move independently, which is what makes a voice sound like another person instead of sped-up tape. Then character effects (robot/whisper modes, ring mod, vibrato, tremolo, drive, bit crush, EQ shelves, reverb), then a soft limiter.

Tested on the host (`tools/dsp_test/run.sh`), including: pitch accuracy within 1% over ±12 semitones, formants following the requested shift, constant loudness, bit-exact passthrough at zero shift, identical output for any audio block size, no clicks when switching voices live, and finite output under extreme settings.

Delay: the frame size plus a small output buffer.
* Default: 2048-point FFT, about 43 ms from the DSP plus the device buffers.
* Fast mode: 1024-point FFT, about half of that. It cannot resolve harmonics of voices below roughly 150 Hz, so deep voices may jump an octave. Use it for higher voices.

## Voice packs

A pack is a `.json` file. Add it with "Add voice pack" in the app. Every field is optional.

```json
{
  "name": "Warm Narrator",
  "emoji": "🎙️",
  "tagline": "Example custom pack",
  "pitch": -2.5, "formant": -1.5,
  "low_db": 4, "high_db": -1,
  "reverb_mix": 0.08, "reverb_size": 0.35,
  "gate_db": -50
}
```

Available keys: `pitch` and `formant` (semitones), `mode` (0 normal, 1 robot, 2 whisper), `ring_hz`, `ring_mix`, `drive`, `crush`, `trem_depth`, `trem_hz`, `vib_depth`, `vib_hz`, `low_db`, `high_db`, `reverb_mix`, `reverb_size`, `gate_db`, `gain_db`, `bypass`.

### Neural packs (neural APK only)

Add `"model": "myvoice.onnx"` (import the `.onnx` file together with the JSON). Optional: `model_rate` (default 16000), `chunk_ms` (40), `context_ms` (200).

Model contract:
* one float input of shape `[1, T]`, mono, at `model_rate`
* one float output of shape `[1, T]` or `[1, 1, T]`, same rate, aligned with the end of the input
* stateless per call: the app feeds `context_ms + chunk_ms` of audio each time and keeps the last `chunk_ms` of the output

The built-in effects (EQ, reverb, gain and so on) still apply on top of the neural voice. Delay is about `chunk_ms` plus the model's inference time plus one chunk of buffering.

This contract is simple on purpose. Models with internal streaming state need a small wrapper that makes them stateless, or a code change in `OrtNeural.kt`.

## Layout

```
app/src/main/cpp/vm_dsp.h     DSP core (header only, no platform code)
app/src/main/cpp/engine.cpp   Oboe full duplex + JNI
app/src/main/java/...         UI, service, voices, packs
app/src/lite, src/neural      the two flavors (neural adds ONNX Runtime)
tools/dsp_test                host tests for the DSP
packs/example-pack.json       sample pack
```

To add a built-in voice, add one `mk(...)` line in `Voices.kt`.
