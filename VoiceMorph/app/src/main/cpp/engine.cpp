// VoiceMorph native engine: Oboe full-duplex (mic in -> DSP -> speaker out) plus JNI.
// The audio callback never allocates, locks or calls into Java.
#include <android/log.h>
#include <jni.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#include "vm_dsp.h"

#define TAG "VoiceMorph"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Single-producer single-consumer float ring. Capacity must be a power of two.
class Ring {
 public:
  void init(uint32_t pow2) {
    buf_.assign(pow2, 0.0f);
    mask_ = pow2 - 1;
    r_.store(0);
    w_.store(0);
  }
  uint32_t push(const float* s, uint32_t n) {
    const uint32_t w = w_.load(std::memory_order_relaxed), r = r_.load(std::memory_order_acquire);
    const uint32_t space = (uint32_t)buf_.size() - (w - r);
    if (n > space) n = space;
    for (uint32_t i = 0; i < n; i++) buf_[(w + i) & mask_] = s[i];
    w_.store(w + n, std::memory_order_release);
    return n;
  }
  uint32_t pop(float* d, uint32_t n) {
    const uint32_t r = r_.load(std::memory_order_relaxed), w = w_.load(std::memory_order_acquire);
    const uint32_t avail = w - r;
    if (n > avail) n = avail;
    for (uint32_t i = 0; i < n; i++) d[i] = buf_[(r + i) & mask_];
    r_.store(r + n, std::memory_order_release);
    return n;
  }

 private:
  std::vector<float> buf_;
  uint32_t mask_ = 0;
  std::atomic<uint32_t> r_{0}, w_{0};
};

constexpr int32_t kChunk = 1024;

class Engine final : public oboe::AudioStreamDataCallback,
                     public oboe::AudioStreamErrorCallback,
                     public std::enable_shared_from_this<Engine> {
 public:
  Engine() {
    for (auto& p : params_) p.store(0.0f);
    params_[vm::P_GATE_DB].store(-90.0f);
    params_[vm::P_TREM_HZ].store(5.0f);
    params_[vm::P_VIB_HZ].store(5.0f);
    params_[vm::P_REVERB_SIZE].store(0.5f);
    nIn_.init(1 << 14);
    nOut_.init(1 << 14);
  }

  // Returns 0 on success, -1 output failed, -2 input failed, -3 start failed.
  int start(int fft, int outDev, bool aec) {
    std::lock_guard<std::mutex> lk(mu_);
    wanted_ = true;
    fft_ = fft;
    outDev_ = outDev;
    aec_ = aec;
    restarts_ = 0;
    return openLocked();
  }

  void stop() {
    std::lock_guard<std::mutex> lk(mu_);
    wanted_ = false;
    closeLocked();
  }

  void setParams(const float* p, int n) {
    for (int i = 0; i < n && i < vm::P_COUNT; i++) params_[i].store(p[i], std::memory_order_relaxed);
  }
  void setNeural(bool on) { neural_.store(on, std::memory_order_release); }
  uint32_t neuralRead(float* d, uint32_t n) { return nIn_.pop(d, n); }
  uint32_t neuralWrite(const float* s, uint32_t n) { return nOut_.push(s, n); }

  void stats(float* out) {
    out[0] = inPk_.exchange(0.0f);
    out[1] = outPk_.exchange(0.0f);
    out[2] = latencyMs_.load();
    out[3] = (float)rate_.load();
  }

  oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* data, int32_t n) override {
    float* out = static_cast<float*>(data);
    if (!in_) {
      std::memset(out, 0, sizeof(float) * (size_t)n);
      return oboe::DataCallbackResult::Continue;
    }
    float p[vm::P_COUNT];
    for (int i = 0; i < vm::P_COUNT; i++) p[i] = params_[i].load(std::memory_order_relaxed);
    dsp_.setParams(p);
    const bool neural = neural_.load(std::memory_order_acquire);

    float inPk = 0, outPk = 0;
    for (int32_t off = 0; off < n; off += kChunk) {
      const int32_t c = std::min<int32_t>(kChunk, n - off);
      int32_t got = 0;
      auto r = in_->read(inBuf_, c, 0);
      if (r.error() == oboe::Result::OK) got = r.value();
      if (got < c) std::memset(inBuf_ + got, 0, sizeof(float) * (size_t)(c - got));

      if (neural) {
        const uint32_t k = nOut_.pop(extBuf_, (uint32_t)c);
        if (k < (uint32_t)c) std::memset(extBuf_ + k, 0, sizeof(float) * (size_t)((uint32_t)c - k));
        dsp_.process(inBuf_, out + off, c, extBuf_, cleanBuf_);
        nIn_.push(cleanBuf_, (uint32_t)c);
      } else {
        nOut_.pop(extBuf_, (uint32_t)c);  // throw away anything a stopped neural worker left behind
        dsp_.process(inBuf_, out + off, c);
      }
      inPk = std::max(inPk, dsp_.lastInPeak());
      outPk = std::max(outPk, dsp_.lastOutPeak());
    }
    if (inPk > inPk_.load(std::memory_order_relaxed)) inPk_.store(inPk, std::memory_order_relaxed);
    if (outPk > outPk_.load(std::memory_order_relaxed)) outPk_.store(outPk, std::memory_order_relaxed);

    // Keep the mic side from building a backlog (that would be added delay).
    int64_t backlog = in_->getFramesWritten() - in_->getFramesRead();
    const int64_t limit = (int64_t)burst_ * 3;
    while (backlog > limit) {
      const int32_t d = (int32_t)std::min<int64_t>(backlog - burst_, kChunk);
      auto r = in_->read(inBuf_, d, 0);
      if (r.error() != oboe::Result::OK || r.value() <= 0) break;
      backlog -= r.value();
    }

    // Grow the output buffer one burst at a time whenever the device underruns.
    auto xr = stream->getXRunCount();
    if (xr.error() == oboe::Result::OK && xr.value() > lastXrun_) {
      lastXrun_ = xr.value();
      const int32_t grown = stream->getBufferSizeInFrames() + burst_;
      auto s = stream->setBufferSizeInFrames(grown);
      if (s.error() == oboe::Result::OK) updateLatency(s.value());
    }
    return oboe::DataCallbackResult::Continue;
  }

  void onErrorAfterClose(oboe::AudioStream*, oboe::Result) override {
    if (!wanted_.load()) return;
    auto self = shared_from_this();
    std::thread([self] {
      std::this_thread::sleep_for(std::chrono::milliseconds(250));
      std::lock_guard<std::mutex> lk(self->mu_);
      if (self->wanted_.load() && self->restarts_++ < 5) self->openLocked();
    }).detach();
  }

 private:
  void updateLatency(int32_t outBufFrames) {
    const float rate = (float)std::max(1, rate_.load());
    const float dsp = (float)dsp_.latencySamples();
    latencyMs_.store((dsp + (float)outBufFrames + 2.0f * (float)burst_) * 1000.0f / rate);
  }

  int openLocked() {
    closeLocked();
    oboe::AudioStreamBuilder ob;
    ob.setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(1)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Speech)
        ->setDeviceId(outDev_)
        ->setFormatConversionAllowed(true)
        ->setChannelConversionAllowed(true)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setDataCallback(shared_from_this())
        ->setErrorCallback(shared_from_this());
    if (ob.openStream(out_) != oboe::Result::OK) {
      LOGE("output open failed");
      out_.reset();
      return -1;
    }
    const int32_t rate = out_->getSampleRate();
    burst_ = std::max<int32_t>(16, out_->getFramesPerBurst());

    const oboe::InputPreset presets[3] = {
        aec_ ? oboe::InputPreset::VoiceCommunication : oboe::InputPreset::Unprocessed,
        oboe::InputPreset::VoiceRecognition, oboe::InputPreset::Generic};
    for (oboe::InputPreset pr : presets) {
      oboe::AudioStreamBuilder ib;
      ib.setDirection(oboe::Direction::Input)
          ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
          ->setSharingMode(oboe::SharingMode::Exclusive)
          ->setFormat(oboe::AudioFormat::Float)
          ->setChannelCount(1)
          ->setSampleRate(rate)
          ->setInputPreset(pr)
          ->setFormatConversionAllowed(true)
          ->setChannelConversionAllowed(true)
          ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium);
      if (ib.openStream(in_) == oboe::Result::OK) break;
      in_.reset();
    }
    if (!in_) {
      LOGE("input open failed");
      closeLocked();
      return -2;
    }

    rate_.store(rate);
    dsp_.init((float)rate, fft_);
    lastXrun_ = 0;
    auto bs = out_->setBufferSizeInFrames(burst_ * 2);
    updateLatency(bs.error() == oboe::Result::OK ? bs.value() : burst_ * 2);

    if (in_->requestStart() != oboe::Result::OK || out_->requestStart() != oboe::Result::OK) {
      LOGE("start failed");
      closeLocked();
      return -3;
    }
    return 0;
  }

  void closeLocked() {
    // Closing the output first guarantees the callback is no longer running.
    if (out_) {
      out_->requestStop();
      out_->close();
      out_.reset();
    }
    if (in_) {
      in_->requestStop();
      in_->close();
      in_.reset();
    }
    rate_.store(0);
  }

  std::mutex mu_;
  std::shared_ptr<oboe::AudioStream> out_, in_;
  vm::VoiceDsp dsp_;
  std::atomic<float> params_[vm::P_COUNT];
  std::atomic<bool> neural_{false}, wanted_{false};
  std::atomic<float> inPk_{0}, outPk_{0}, latencyMs_{0};
  std::atomic<int32_t> rate_{0};
  Ring nIn_, nOut_;
  float inBuf_[kChunk], extBuf_[kChunk], cleanBuf_[kChunk];
  int32_t burst_ = 192, lastXrun_ = 0;
  int fft_ = 2048, outDev_ = 0, restarts_ = 0;
  bool aec_ = false;
};

std::shared_ptr<Engine> g_engine = std::make_shared<Engine>();

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL Java_app_voicemorph_Native_start(JNIEnv*, jclass, jint fft, jint outDev,
                                                         jboolean aec) {
  return g_engine->start(fft, outDev, aec == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_app_voicemorph_Native_stop(JNIEnv*, jclass) { g_engine->stop(); }

JNIEXPORT void JNICALL Java_app_voicemorph_Native_setParams(JNIEnv* env, jclass, jfloatArray a) {
  float t[vm::P_COUNT];
  jsize n = env->GetArrayLength(a);
  if (n > vm::P_COUNT) n = vm::P_COUNT;
  env->GetFloatArrayRegion(a, 0, n, t);
  g_engine->setParams(t, (int)n);
}

// out[0]=input peak, [1]=output peak (both since the last call), [2]=latency ms, [3]=sample rate
JNIEXPORT void JNICALL Java_app_voicemorph_Native_getStats(JNIEnv* env, jclass, jfloatArray a) {
  float t[4];
  g_engine->stats(t);
  env->SetFloatArrayRegion(a, 0, 4, t);
}

JNIEXPORT void JNICALL Java_app_voicemorph_Native_setNeural(JNIEnv*, jclass, jboolean on) {
  g_engine->setNeural(on == JNI_TRUE);
}

JNIEXPORT jint JNICALL Java_app_voicemorph_Native_neuralRead(JNIEnv* env, jclass, jfloatArray a,
                                                              jint n) {
  if (n <= 0) return 0;
  std::vector<float> tmp((size_t)n);
  const uint32_t got = g_engine->neuralRead(tmp.data(), (uint32_t)n);
  if (got) env->SetFloatArrayRegion(a, 0, (jsize)got, tmp.data());
  return (jint)got;
}

JNIEXPORT jint JNICALL Java_app_voicemorph_Native_neuralWrite(JNIEnv* env, jclass, jfloatArray a,
                                                               jint n) {
  if (n <= 0) return 0;
  std::vector<float> tmp((size_t)n);
  env->GetFloatArrayRegion(a, 0, n, tmp.data());
  return (jint)g_engine->neuralWrite(tmp.data(), (uint32_t)n);
}

}  // extern "C"
