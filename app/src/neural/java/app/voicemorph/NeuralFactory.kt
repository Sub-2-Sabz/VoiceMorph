package app.voicemorph

/** Neural build: ONNX Runtime is bundled. */
object NeuralFactory {
    const val available = true
    fun create(): NeuralEngine? = OrtNeural()
}
