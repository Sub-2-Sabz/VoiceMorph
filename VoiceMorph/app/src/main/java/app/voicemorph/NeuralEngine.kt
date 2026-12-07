package app.voicemorph

/**
 * Hook for neural voice conversion. The "lite" build has no implementation; the "neural" build
 * runs an ONNX model on a background thread and exchanges audio with the native engine through
 * Native.neuralRead / Native.neuralWrite.
 *
 * Model contract (see README): one float input [1, T] and one float output [1, T] (or [1,1,T]),
 * mono audio at the pack's model_rate, output aligned with the end of the input window.
 */
interface NeuralEngine {
    /** Slow. Loads the model. Returns an error message, or null on success. */
    fun load(modelPath: String): String?

    /** Starts streaming. Call after Native.setNeural(true). */
    fun startWorker(deviceRate: Int, modelRate: Int, chunkMs: Int, ctxMs: Int)

    fun stop()
}
