// VoiceMorph DSP core: header-only, no platform dependencies (testable on any host).
//
// Signal path (mono, any sample rate):
//   in -> highpass -> noise gate -> STFT pitch/formant shifter -> character effects -> limiter -> out
//
// The shifter separates each frame into a spectral envelope (cepstral smoothing) and a flattened
// excitation. Pitch moves the excitation, formants move the envelope, so the two are independent.
// That is what makes a voice sound like a different person instead of a sped-up tape.
//
// Latency of the shifter is exactly fftSize samples (1024 or 2048).
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace vm {

// Parameter slots. Keep this order in sync with Params.kt (object P).
enum Param {
  P_PITCH = 0,   // semitones, -24..24
  P_FORMANT,     // semitones, -12..12
  P_MODE,        // 0 normal, 1 robot, 2 whisper
  P_RING_HZ,     // ring modulator frequency, 0 = off
  P_RING_MIX,    // 0..1
  P_DRIVE,       // 0..1
  P_CRUSH,       // 0..1
  P_TREM_DEPTH,  // 0..1
  P_TREM_HZ,
  P_VIB_DEPTH,   // semitones
  P_VIB_HZ,
  P_LOW_DB,      // low shelf, dB
  P_HIGH_DB,     // high shelf, dB
  P_REVERB_MIX,  // 0..1
  P_REVERB_SIZE, // 0..1
  P_GATE_DB,     // noise gate threshold, <= -89 means off
  P_GAIN_DB,     // output gain
  P_BYPASS,      // >0.5 passes the (gated) dry voice through
  P_COUNT
};

namespace detail {

constexpr float kPi = 3.14159265358979f;
constexpr float kTwoPi = 6.28318530717959f;
constexpr double kTwoPiD = 6.283185307179586;

inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline float dbToLin(float db) { return std::pow(10.0f, db * 0.05f); }
inline float semisToRatio(float s) { return std::exp2(s * (1.0f / 12.0f)); }
inline float noDenormal(float x) { return x + 1e-18f; }

// In-place radix-2 complex FFT. inverse=true applies the 1/N scale.
class FFT {
 public:
  void init(int n) {
    n_ = n;
    int lg = 0;
    while ((1 << lg) < n) lg++;
    cos_.resize(n / 2);
    sin_.resize(n / 2);
    rev_.resize(n);
    for (int i = 0; i < n / 2; i++) {
      cos_[i] = (float)std::cos(kTwoPiD * i / n);
      sin_[i] = (float)std::sin(kTwoPiD * i / n);
    }
    for (int i = 0; i < n; i++) {
      int r = 0;
      for (int b = 0; b < lg; b++)
        if (i & (1 << b)) r |= 1 << (lg - 1 - b);
      rev_[i] = r;
    }
  }

  void run(float* re, float* im, bool inverse) const {
    const int n = n_;
    for (int i = 0; i < n; i++) {
      int j = rev_[i];
      if (j > i) {
        std::swap(re[i], re[j]);
        std::swap(im[i], im[j]);
      }
    }
    for (int len = 2; len <= n; len <<= 1) {
      const int half = len >> 1, step = n / len;
      for (int i = 0; i < n; i += len) {
        for (int j = 0, k = 0; j < half; j++, k += step) {
          const float wr = cos_[k];
          const float wi = inverse ? sin_[k] : -sin_[k];
          const int a = i + j, b = a + half;
          const float tr = re[b] * wr - im[b] * wi;
          const float ti = re[b] * wi + im[b] * wr;
          re[b] = re[a] - tr;
          im[b] = im[a] - ti;
          re[a] += tr;
          im[a] += ti;
        }
      }
    }
    if (inverse) {
      const float s = 1.0f / (float)n;
      for (int i = 0; i < n; i++) {
        re[i] *= s;
        im[i] *= s;
      }
    }
  }

 private:
  int n_ = 0;
  std::vector<float> cos_, sin_;
  std::vector<int> rev_;
};

// RBJ biquad, transposed direct form II.
struct Biquad {
  float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;

  float process(float x) {
    const float y = b0 * x + z1;
    z1 = noDenormal(b1 * x - a1 * y + z2);
    z2 = noDenormal(b2 * x - a2 * y);
    return y;
  }

  void set(double nb0, double nb1, double nb2, double na0, double na1, double na2) {
    b0 = (float)(nb0 / na0);
    b1 = (float)(nb1 / na0);
    b2 = (float)(nb2 / na0);
    a1 = (float)(na1 / na0);
    a2 = (float)(na2 / na0);
  }

  void highpass(double fs, double f0, double q) {
    const double w = 6.283185307179586 * f0 / fs, c = std::cos(w), al = std::sin(w) / (2 * q);
    set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
  }

  void lowShelf(double fs, double f0, double db) {
    const double A = std::pow(10.0, db / 40.0), w = 6.283185307179586 * f0 / fs;
    const double c = std::cos(w), s = std::sin(w), al = s / 2 * std::sqrt(2.0);
    const double t = 2 * std::sqrt(A) * al;
    set(A * ((A + 1) - (A - 1) * c + t), 2 * A * ((A - 1) - (A + 1) * c),
        A * ((A + 1) - (A - 1) * c - t), (A + 1) + (A - 1) * c + t, -2 * ((A - 1) + (A + 1) * c),
        (A + 1) + (A - 1) * c - t);
  }

  void highShelf(double fs, double f0, double db) {
    const double A = std::pow(10.0, db / 40.0), w = 6.283185307179586 * f0 / fs;
    const double c = std::cos(w), s = std::sin(w), al = s / 2 * std::sqrt(2.0);
    const double t = 2 * std::sqrt(A) * al;
    set(A * ((A + 1) + (A - 1) * c + t), -2 * A * ((A - 1) + (A + 1) * c),
        A * ((A + 1) + (A - 1) * c - t), (A + 1) - (A - 1) * c + t, 2 * ((A - 1) - (A + 1) * c),
        (A + 1) - (A - 1) * c - t);
  }
};

// Small Freeverb-style reverb: 4 damped combs + 2 allpasses.
class Reverb {
 public:
  void init(float sr) {
    static const int combT[4] = {1116, 1188, 1277, 1356};
    static const int apT[2] = {556, 441};
    const float s = sr / 44100.0f;
    for (int i = 0; i < 4; i++) {
      comb_[i].buf.assign((size_t)(combT[i] * s) + 1, 0.0f);
      comb_[i].idx = 0;
      comb_[i].store = 0;
    }
    for (int i = 0; i < 2; i++) {
      ap_[i].buf.assign((size_t)(apT[i] * s) + 1, 0.0f);
      ap_[i].idx = 0;
    }
  }

  float process(float x, float feedback) {
    const float in = x * 0.03f;
    float sum = 0;
    for (int i = 0; i < 4; i++) {
      Comb& c = comb_[i];
      const float y = c.buf[c.idx];
      c.store = noDenormal(y * (1.0f - kDamp) + c.store * kDamp);
      c.buf[c.idx] = noDenormal(in + c.store * feedback);
      if (++c.idx >= c.buf.size()) c.idx = 0;
      sum += y;
    }
    for (int i = 0; i < 2; i++) {
      Allpass& a = ap_[i];
      const float b = a.buf[a.idx];
      const float y = -sum + b;
      a.buf[a.idx] = noDenormal(sum + b * 0.5f);
      if (++a.idx >= a.buf.size()) a.idx = 0;
      sum = y;
    }
    return sum;
  }

 private:
  static constexpr float kDamp = 0.3f;
  struct Comb {
    std::vector<float> buf;
    size_t idx = 0;
    float store = 0;
  };
  struct Allpass {
    std::vector<float> buf;
    size_t idx = 0;
  };
  Comb comb_[4];
  Allpass ap_[2];
};

}  // namespace detail

class VoiceDsp {
 public:
  // fftSize must be 1024 or 2048 (any power of two >= 256 works).
  void init(float sampleRate, int fftSize) {
    using namespace detail;
    sr_ = sampleRate;
    N_ = fftSize;
    H_ = N_ / 4;
    half_ = N_ / 2;
    fft_.init(N_);

    window_.resize(N_);
    for (int i = 0; i < N_; i++) window_[i] = 0.5f - 0.5f * (float)std::cos(kTwoPiD * i / N_);

    inRing_.assign(N_, 0.0f);
    inPos_ = 0;
    hopCnt_ = 0;
    outAccum_.assign(N_, 0.0f);
    qMask_ = 2 * N_ - 1;
    outQ_.assign(2 * N_, 0.0f);
    qRead_ = 0;
    qWrite_ = (uint32_t)H_;  // H zeros of prefill keep the queue from ever running dry

    re_.assign(N_, 0.0f);
    im_.assign(N_, 0.0f);
    cre_.assign(N_, 0.0f);
    cim_.assign(N_, 0.0f);
    const int bins = half_ + 1;
    mag_.assign(bins, 0.0f);
    ph_.assign(bins, 0.0f);
    freq_.assign(bins, 0.0f);
    env_.assign(bins, 1.0f);
    envW_.assign(bins, 1.0f);
    flat_.assign(bins, 0.0f);
    lastPhase_.assign(bins, 0.0);
    pk_.assign(bins, 0);
    prevPk_.assign(bins, 0);
    region_.assign(bins, 0);
    curPkPhase_.assign(bins, 0.0);
    prevPkPhase_.assign(bins, 0.0);
    prevNp_ = 0;

    expct_ = kTwoPiD * H_ / N_;
    lifterQ_ = (int)(sr_ / 500.0f);
    lifterQ_ = std::max(16, std::min(lifterQ_, N_ / 4));

    pitchSm_ = formantSm_ = 0;
    vibPhase_ = 0;

    hp_.highpass(sr_, 70.0, 0.707);
    hp_.z1 = hp_.z2 = 0;
    lowEq_ = Biquad();
    highEq_ = Biquad();
    eqDirty_ = true;
    reverb_.init(sr_);

    gateEnv_ = 0;
    gateGain_ = 1;
    gateHold_ = 0;
    gateRel_ = std::exp(-1.0f / (0.05f * sr_));
    gateAtk_ = 1.0f - std::exp(-1.0f / (0.003f * sr_));
    gateRelG_ = 1.0f - std::exp(-1.0f / (0.08f * sr_));
    gateHoldSamples_ = (int)(0.12f * sr_);
    bypCoef_ = 1.0f - std::exp(-1.0f / (0.01f * sr_));
    gainCoef_ = 1.0f - std::exp(-1.0f / (0.02f * sr_));
    byp_ = 0;
    gain_ = 1;
    ringPhase_ = tremPhase_ = 0;
    crushHold_ = 0;
    crushCnt_ = 0;
    crushVal_ = 0;
    rng_ = 0x1234567u;

    float defaults[P_COUNT] = {0};
    defaults[P_GATE_DB] = -90.0f;
    defaults[P_TREM_HZ] = 5.0f;
    defaults[P_VIB_HZ] = 5.0f;
    defaults[P_REVERB_SIZE] = 0.5f;
    setParams(defaults);
    inited_ = true;
  }

  int latencySamples() const { return N_; }

  // Cheap: call as often as you like. Reads P_COUNT floats.
  void setParams(const float* p) {
    using namespace detail;
    pitchT_ = clampf(p[P_PITCH], -24.0f, 24.0f);
    formantT_ = clampf(p[P_FORMANT], -12.0f, 12.0f);
    mode_ = (int)(clampf(p[P_MODE], 0.0f, 2.0f) + 0.5f);
    ringHz_ = clampf(p[P_RING_HZ], 0.0f, 3000.0f);
    ringMix_ = clampf(p[P_RING_MIX], 0.0f, 1.0f);
    drive_ = clampf(p[P_DRIVE], 0.0f, 1.0f);
    crush_ = clampf(p[P_CRUSH], 0.0f, 1.0f);
    tremDepth_ = clampf(p[P_TREM_DEPTH], 0.0f, 1.0f);
    tremHz_ = clampf(p[P_TREM_HZ], 0.1f, 30.0f);
    vibDepth_ = clampf(p[P_VIB_DEPTH], 0.0f, 4.0f);
    vibHz_ = clampf(p[P_VIB_HZ], 0.1f, 20.0f);
    const float lo = clampf(p[P_LOW_DB], -18.0f, 18.0f);
    const float hi = clampf(p[P_HIGH_DB], -18.0f, 18.0f);
    if (lo != lowDb_ || hi != highDb_) {
      lowDb_ = lo;
      highDb_ = hi;
      eqDirty_ = true;
    }
    revMix_ = clampf(p[P_REVERB_MIX], 0.0f, 1.0f);
    revFb_ = 0.70f + 0.27f * clampf(p[P_REVERB_SIZE], 0.0f, 1.0f);
    gateDb_ = clampf(p[P_GATE_DB], -90.0f, -10.0f);
    gainT_ = dbToLin(clampf(p[P_GAIN_DB], -24.0f, 24.0f));
    bypT_ = p[P_BYPASS] > 0.5f ? 1.0f : 0.0f;
  }

  // Processes n mono samples. in and out may alias.
  // ext   (optional): an external "wet" voice, e.g. from a neural model. When given, the built-in
  //                   shifter is skipped and ext goes through the character effects instead.
  // clean (optional): receives the cleaned input (high-passed, gated) so it can be fed to a model.
  void process(const float* in, float* out, int n, const float* ext = nullptr, float* clean = nullptr) {
    using namespace detail;
    if (!inited_) {
      if (in != out) std::memcpy(out, in, sizeof(float) * (size_t)n);
      return;
    }
    if (eqDirty_) {
      lowEq_.lowShelf(sr_, 200.0, lowDb_);
      highEq_.highShelf(sr_, 3500.0, highDb_);
      eqDirty_ = false;
    }
    const bool gateOn = gateDb_ > -89.0f;
    const float gateThr = dbToLin(gateDb_);
    const bool ringOn = ringHz_ > 0.5f && ringMix_ > 0.001f;
    const bool crushOn = crush_ > 0.01f;
    if (crushOn) {
      crushHold_ = 1 + (int)(crush_ * 6.0f);
      crushLevels_ = std::pow(2.0f, 15.0f - crush_ * 11.0f);  // 15 bits .. 4 bits
    }
    const float ringInc = kTwoPi * ringHz_ / sr_;
    const float tremInc = kTwoPi * tremHz_ / sr_;
    const float driveGain = 1.0f + drive_ * 8.0f;
    const float driveNorm = 1.0f / std::tanh(driveGain);

    float inPk = 0, outPk = 0;
    for (int i = 0; i < n; i++) {
      float x = in[i];
      inPk = std::max(inPk, std::fabs(x));

      // clean up the input
      x = hp_.process(x);
      if (gateOn) {
        const float a = std::fabs(x);
        gateEnv_ = a > gateEnv_ ? a : gateEnv_ * gateRel_;
        if (gateEnv_ > gateThr) gateHold_ = gateHoldSamples_;
        float target = 0;
        if (gateHold_ > 0) {
          gateHold_--;
          target = 1;
        }
        gateGain_ += (target - gateGain_) * (target > gateGain_ ? gateAtk_ : gateRelG_);
      } else {
        gateGain_ += (1.0f - gateGain_) * gateAtk_;
      }
      x *= gateGain_;
      if (clean) clean[i] = x;

      float wet = 0;
      if (ext) {
        wet = ext[i];
      } else {
        // feed the shifter
        inRing_[inPos_] = x;
        inPos_ = (inPos_ + 1) & (N_ - 1);
        if (++hopCnt_ >= H_) {
          hopCnt_ = 0;
          processFrame();
        }
        if ((int32_t)(qWrite_ - qRead_) > 0) wet = outQ_[qRead_ & qMask_];
        qRead_++;
      }
      if (!std::isfinite(wet)) wet = 0;

      // character effects
      if (ringOn) {
        wet *= (1.0f - ringMix_) + ringMix_ * std::sin(ringPhase_);
        ringPhase_ += ringInc;
        if (ringPhase_ > kTwoPi) ringPhase_ -= kTwoPi;
      }
      if (tremDepth_ > 0.001f) {
        wet *= 1.0f - tremDepth_ * (0.5f + 0.5f * std::sin(tremPhase_));
        tremPhase_ += tremInc;
        if (tremPhase_ > kTwoPi) tremPhase_ -= kTwoPi;
      }
      if (crushOn) {
        if (++crushCnt_ >= crushHold_) {
          crushCnt_ = 0;
          crushVal_ = std::round(wet * crushLevels_) / crushLevels_;
        }
        wet = crushVal_;
      }
      if (drive_ > 0.01f) wet = std::tanh(wet * driveGain) * driveNorm;
      wet = highEq_.process(lowEq_.process(wet));
      if (revMix_ > 0.001f) wet += reverb_.process(wet, revFb_) * revMix_;

      // dry/wet crossfade for bypass, then output gain and limiter
      byp_ += (bypT_ - byp_) * bypCoef_;
      float y = wet + byp_ * (x - wet);
      gain_ += (gainT_ - gain_) * gainCoef_;
      y *= gain_;
      y = softLimit(y);
      out[i] = y;
      outPk = std::max(outPk, std::fabs(y));
    }
    inPeak_ = inPk;
    outPeak_ = outPk;
  }

  float lastInPeak() const { return inPeak_; }
  float lastOutPeak() const { return outPeak_; }

 private:
  static float softLimit(float x) {
    const float a = std::fabs(x);
    if (a < 0.8f) return x;
    const float y = 0.8f + 0.2f * std::tanh((a - 0.8f) * 5.0f);
    return x < 0 ? -y : y;
  }

  // Level correction for the phase modes (random and zero phase overlap-add differently).
  float modeGain() const { return mode_ == 2 ? kWhisperGain : (mode_ == 1 ? kRobotGain : 1.0f); }

  float randPhase() {
    rng_ ^= rng_ << 13;
    rng_ ^= rng_ >> 17;
    rng_ ^= rng_ << 5;
    return (float)(rng_ & 0xFFFFFF) * (detail::kTwoPi / 16777216.0f);
  }

  void processFrame() {
    using namespace detail;
    const int N = N_, half = half_;

    // 1. windowed frame, oldest sample first
    int p = inPos_;
    for (int i = 0; i < N; i++) {
      re_[i] = inRing_[p] * window_[i];
      im_[i] = 0.0f;
      p = (p + 1) & (N - 1);
    }
    fft_.run(re_.data(), im_.data(), false);
    float energyIn = 0;
    for (int k = 0; k <= half; k++) {
      const float r = re_[k], m = im_[k];
      mag_[k] = std::sqrt(r * r + m * m);
      ph_[k] = std::atan2(m, r);
      energyIn += mag_[k] * mag_[k];
    }

    // 2. spectral envelope by cepstral smoothing of the log magnitude
    for (int k = 0; k <= half; k++) {
      cre_[k] = std::log(mag_[k] + 1e-7f);
      cim_[k] = 0.0f;
    }
    for (int k = 1; k < half; k++) {
      cre_[N - k] = cre_[k];
      cim_[N - k] = 0.0f;
    }
    fft_.run(cre_.data(), cim_.data(), true);
    const int Q = lifterQ_;
    for (int n = 0; n < Q; n++) {
      const float w = n == 0 ? 1.0f : 0.5f + 0.5f * std::cos(kPi * (float)n / (float)Q);
      cre_[n] *= w;
      if (n > 0) cre_[N - n] *= w;
    }
    for (int n = Q; n <= N - Q; n++) cre_[n] = 0.0f;
    for (int n = 0; n < N; n++) cim_[n] = 0.0f;
    fft_.run(cre_.data(), cim_.data(), false);
    for (int k = 0; k <= half; k++) {
      env_[k] = std::exp(clampf(cre_[k], -25.0f, 25.0f));
      flat_[k] = mag_[k] / env_[k];
    }

    // 3. true frequency of every bin from the phase advance (in bins)
    for (int k = 0; k <= half; k++) {
      double d = (double)ph_[k] - lastPhase_[k];
      lastPhase_[k] = ph_[k];
      d -= (double)k * expct_;
      d -= kTwoPiD * std::floor(d / kTwoPiD + 0.5);
      freq_[k] = (float)k + (float)(d / expct_);
    }

    // 4. smoothed pitch and formant ratios, vibrato on top
    vibPhase_ += kTwoPi * vibHz_ * (float)H_ / sr_;
    if (vibPhase_ > kTwoPi) vibPhase_ -= kTwoPi;
    const float pitchTarget = pitchT_ + vibDepth_ * std::sin(vibPhase_);
    pitchSm_ += 0.4f * (pitchTarget - pitchSm_);
    formantSm_ += 0.25f * (formantT_ - formantSm_);
    const float rp = semisToRatio(pitchSm_);
    const float rf = semisToRatio(formantSm_);
    const float invP = 1.0f / rp, invF = 1.0f / rf;

    // 5. warp the envelope by the formant ratio
    float energyEnv = 0;
    for (int kk = 0; kk <= half; kk++) {
      float pos = (float)kk * invF;
      if (pos > (float)half) pos = (float)half;
      const int j = (int)pos;
      const int j1 = j < half ? j + 1 : half;
      const float fr = pos - (float)j;
      envW_[kk] = env_[j] + (env_[j1] - env_[j]) * fr;
      energyEnv += envW_[kk] * envW_[kk];
    }
    const float whisperScale = std::sqrt(energyIn / (energyEnv + 1e-12f));

    // 6a. spectral peaks of the source. Each peak keeps its own running synthesis phase, and the
    // bins around it keep their phase relative to the peak ("identity phase locking"). Without
    // this a shifted voice sounds smeared and loses several dB of level.
    float maxMag = 0;
    for (int k = 0; k <= half; k++) maxMag = std::max(maxMag, mag_[k]);
    int np = 0;
    if (maxMag > 1e-5f) {
      const float floorMag = maxMag * 1e-3f;
      for (int k = 2; k <= half - 2; k++) {
        const float v = mag_[k];
        if (v > floorMag && v > mag_[k - 1] && v >= mag_[k + 1] && v > mag_[k - 2] && v >= mag_[k + 2])
          pk_[np++] = k;
      }
    }
    const bool unity = std::fabs(pitchSm_) < 0.002f && std::fabs(pitchT_) < 0.002f && vibDepth_ < 0.002f;
    int q = 0;
    for (int i = 0; i < np; i++) {
      const int pb = pk_[i];
      while (q < prevNp_ && prevPk_[q] < pb - 3) q++;
      int match = -1;
      if (q < prevNp_ && std::abs(prevPk_[q] - pb) <= 3) match = q;
      if (q + 1 < prevNp_ && std::abs(prevPk_[q + 1] - pb) <= 3 &&
          (match < 0 || std::abs(prevPk_[q + 1] - pb) < std::abs(prevPk_[q] - pb)))
        match = q + 1;
      // With no pitch shift the analysis phase is already the right answer; following it keeps
      // the signal bit-exact instead of letting small frequency estimate errors drift.
      double ph = (match >= 0 && !unity) ? prevPkPhase_[match] + (double)freq_[pb] * rp * expct_
                                         : (double)ph_[pb];
      ph -= kTwoPiD * std::floor(ph / kTwoPiD);
      curPkPhase_[i] = ph;
    }
    {
      int pi = 0;
      for (int k = 0; k <= half; k++) {
        while (pi + 1 < np && k > (pk_[pi] + pk_[pi + 1]) / 2) pi++;
        region_[k] = pi;
      }
    }

    // 6b. rebuild the spectrum: excitation moved by the pitch ratio, shaped by the warped envelope
    for (int kk = 0; kk <= half; kk++) {
      const float src = (float)kk * invP;
      int j0 = (int)src;
      if (j0 > half) j0 = half;
      const int j1 = j0 < half ? j0 + 1 : half;
      const float fr = src - (float)j0;
      int jn = (int)(src + 0.5f);
      if (jn > half) jn = half;
      float exc = flat_[j0] + (flat_[j1] - flat_[j0]) * fr;
      if (src > (float)half) exc = 0.0f;

      float m;
      if (mode_ == 2) {
        m = envW_[kk] * whisperScale;
      } else {
        m = exc * envW_[kk];
      }

      float outPh;
      if (mode_ == 1) {
        outPh = (kk & 1) ? kPi : 0.0f;  // zero phase delayed by N/2: a pulse in the window centre
      } else if (mode_ == 2) {
        outPh = randPhase();
      } else if (np > 0) {
        const int r = region_[jn];
        outPh = (float)curPkPhase_[r] + (ph_[jn] - ph_[pk_[r]]);
      } else {
        outPh = ph_[jn];
      }
      if (kk == 0 || kk == half) outPh = 0.0f;
      re_[kk] = m * std::cos(outPh);
      im_[kk] = m * std::sin(outPh);
    }
    for (int i = 0; i < np; i++) {
      prevPk_[i] = pk_[i];
      prevPkPhase_[i] = curPkPhase_[i];
    }
    prevNp_ = np;
    for (int k = 1; k < half; k++) {
      re_[N - k] = re_[k];
      im_[N - k] = -im_[k];
    }
    fft_.run(re_.data(), im_.data(), true);

    // 7. window again and overlap-add. Random and zero phase add up differently from a coherent
    // voice, so those two modes get a fixed correction (smoothed so switching does not click).
    normGain_ += 0.35f * (modeGain() - normGain_);
    const float olaScale = normGain_ / 1.5f;  // Hann^2 at 75% overlap sums to 1.5
    for (int i = 0; i < N; i++) outAccum_[i] += re_[i] * window_[i] * olaScale;

    // 8. keep loudness steady. Moving the pitch changes how many harmonics fit under the envelope.
    // The first hop of the accumulator lines up exactly with the oldest hop of the input ring, so
    // the two can be compared directly. Skipped when nothing is shifted: that path stays bit-exact.
    const bool shifted = !(unity && std::fabs(formantSm_) < 0.002f);
    float target = 1.0f;
    if (mode_ == 0 && shifted) {
      float eIn = 0, eOut = 0;
      int pp = inPos_;
      for (int i = 0; i < H_; i++) {
        const float a = inRing_[pp];
        const float b = outAccum_[i];
        eIn += a * a;
        eOut += b * b;
        pp = (pp + 1) & (N - 1);
      }
      target = eIn > 1e-6f * (float)H_ ? clampf(std::sqrt(eIn / (eOut + 1e-12f)), 0.5f, 3.0f) : hopGain_;
    }
    hopGain_ += 0.12f * (target - hopGain_);

    // 9. emit one hop
    for (int i = 0; i < H_; i++) outQ_[(qWrite_++) & qMask_] = outAccum_[i] * hopGain_;
    std::memmove(outAccum_.data(), outAccum_.data() + H_, sizeof(float) * (size_t)(N - H_));
    std::memset(outAccum_.data() + (N - H_), 0, sizeof(float) * (size_t)H_);
  }

  static constexpr float kWhisperGain = 2.0f;  // measured: random-phase overlap-add loses 6 dB
  static constexpr float kRobotGain = 1.3f;    // measured: centred pulse loses about 2.3 dB
  float normGain_ = 1.0f, hopGain_ = 1.0f;

  bool inited_ = false;
  float sr_ = 48000;
  int N_ = 2048, H_ = 512, half_ = 1024, lifterQ_ = 96;
  double expct_ = 1.5707963267948966;
  detail::FFT fft_;
  std::vector<float> window_, inRing_, outAccum_, outQ_, re_, im_, cre_, cim_;
  std::vector<float> mag_, ph_, freq_, env_, envW_, flat_;
  std::vector<double> lastPhase_, curPkPhase_, prevPkPhase_;
  std::vector<int> pk_, prevPk_, region_;
  int prevNp_ = 0;
  int inPos_ = 0, hopCnt_ = 0;
  uint32_t qRead_ = 0, qWrite_ = 0, qMask_ = 0;

  // parameters (targets)
  float pitchT_ = 0, formantT_ = 0, ringHz_ = 0, ringMix_ = 0, drive_ = 0, crush_ = 0;
  float tremDepth_ = 0, tremHz_ = 5, vibDepth_ = 0, vibHz_ = 5;
  float lowDb_ = 1000, highDb_ = 1000, revMix_ = 0, revFb_ = 0.8f, gateDb_ = -90, gainT_ = 1;
  float bypT_ = 0;
  int mode_ = 0;
  bool eqDirty_ = true;

  // state
  float pitchSm_ = 0, formantSm_ = 0, vibPhase_ = 0;
  float gateEnv_ = 0, gateGain_ = 1, gateRel_ = 0.999f, gateAtk_ = 0.1f, gateRelG_ = 0.001f;
  int gateHold_ = 0, gateHoldSamples_ = 5000;
  float bypCoef_ = 0.002f, gainCoef_ = 0.001f, byp_ = 0, gain_ = 1;
  float ringPhase_ = 0, tremPhase_ = 0;
  int crushHold_ = 1, crushCnt_ = 0;
  float crushVal_ = 0, crushLevels_ = 32768;
  uint32_t rng_ = 1;
  float inPeak_ = 0, outPeak_ = 0;
  detail::Biquad hp_, lowEq_, highEq_;
  detail::Reverb reverb_;
};

}  // namespace vm
