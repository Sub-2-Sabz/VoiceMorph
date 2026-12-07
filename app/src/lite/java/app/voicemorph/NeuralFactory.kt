package app.voicemorph

/** Lite build: no neural runtime is bundled. */
object NeuralFactory {
    const val available = false
    fun create(): NeuralEngine? = null
}
