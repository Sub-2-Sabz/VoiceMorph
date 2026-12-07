package app.voicemorph

/** Thin bridge to libvoicemorph.so (see src/main/cpp/engine.cpp). */
object Native {
    init {
        System.loadLibrary("voicemorph")
    }

    /** 0 = ok, -1 output failed, -2 microphone failed, -3 start failed. */
    @JvmStatic external fun start(fft: Int, outDevice: Int, aec: Boolean): Int
    @JvmStatic external fun stop()

    /** Always [P.COUNT] floats, indexed by the constants in [P]. */
    @JvmStatic external fun setParams(p: FloatArray)

    /** out = [inputPeak, outputPeak, latencyMs, sampleRate]; peaks reset on every call. */
    @JvmStatic external fun getStats(out: FloatArray)

    @JvmStatic external fun setNeural(on: Boolean)
    @JvmStatic external fun neuralRead(dst: FloatArray, n: Int): Int
    @JvmStatic external fun neuralWrite(src: FloatArray, n: Int): Int
}
