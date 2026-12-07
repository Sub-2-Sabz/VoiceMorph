// Host-only C API around vm_dsp.h so numpy can drive the DSP through ctypes.
#include "vm_dsp.h"

extern "C" {
void* vm_new(float sr, int fft) {
  vm::VoiceDsp* d = new vm::VoiceDsp();
  d->init(sr, fft);
  return d;
}
void vm_free(void* d) { delete (vm::VoiceDsp*)d; }
void vm_params(void* d, const float* p) { ((vm::VoiceDsp*)d)->setParams(p); }
void vm_process(void* d, const float* in, float* out, int n) { ((vm::VoiceDsp*)d)->process(in, out, n); }
int vm_latency(void* d) { return ((vm::VoiceDsp*)d)->latencySamples(); }
void vm_process_ext(void* d, const float* in, float* out, int n, const float* ext, float* clean) {
  ((vm::VoiceDsp*)d)->process(in, out, n, ext, clean);
}
}
