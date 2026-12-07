package app.voicemorph

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max

/** Streaming ONNX voice conversion. Latency = chunk length + inference time + one chunk of jitter buffer. */
class OrtNeural : NeuralEngine {
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun load(modelPath: String): String? {
        stop()
        return try {
            val e = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            session?.close()
            session = e.createSession(modelPath, opts)
            env = e
            null
        } catch (t: Throwable) {
            "Could not load model: ${t.message}"
        }
    }

    override fun startWorker(deviceRate: Int, modelRate: Int, chunkMs: Int, ctxMs: Int) {
        val e = env ?: return
        val s = session ?: return
        val inName = s.inputNames.first()
        running = true
        thread = Thread({
            try {
                loop(e, s, inName, deviceRate, modelRate, chunkMs, ctxMs)
            } catch (t: Throwable) {
                Log.e("VoiceMorph", "neural worker stopped", t)
            }
        }, "vm-neural").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    override fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    private fun loop(e: OrtEnvironment, s: OrtSession, inName: String, devRate: Int, mRate: Int, chunkMs: Int, ctxMs: Int) {
        val chunkM = mRate * chunkMs / 1000
        val ctxM = mRate * ctxMs / 1000
        val chunkD = devRate * chunkMs / 1000
        val down = Resampler(devRate, mRate)
        val up = Resampler(mRate, devRate)
        val tmp = FloatArray(4096)
        val mBuf = FloatArray(tmp.size * 4 + 8)
        val chunk = FloatArray(chunkM)
        val upBuf = FloatArray((chunkM.toLong() * devRate / mRate).toInt() + 16)
        val hist = FloatArray(ctxM + chunkM)
        val shape = longArrayOf(1, hist.size.toLong())
        val fifo = FloatQueue()

        while (Native.neuralRead(tmp, tmp.size) > 0) { /* drop stale input */ }
        Native.neuralWrite(FloatArray(chunkD), chunkD) // one chunk of silence as jitter buffer

        while (running) {
            val got = Native.neuralRead(tmp, tmp.size)
            if (got == 0) {
                Thread.sleep(2)
            } else {
                val m = down.process(tmp, 0, got, mBuf)
                fifo.push(mBuf, m)
            }
            while (running && fifo.size >= chunkM) {
                fifo.pop(chunk, chunkM)
                System.arraycopy(hist, chunkM, hist, 0, ctxM)
                System.arraycopy(chunk, 0, hist, ctxM, chunkM)
                OnnxTensor.createTensor(e, FloatBuffer.wrap(hist), shape).use { t ->
                    s.run(mapOf(inName to t)).use { r ->
                        val y = firstFloats(r.get(0).value) ?: return@use
                        val off = y.size - chunkM
                        if (off < 0) return@use
                        val n = up.process(y, off, chunkM, upBuf)
                        Native.neuralWrite(upBuf, n)
                        Unit
                    }
                }
            }
        }
    }

    private fun firstFloats(v: Any?): FloatArray? = when (v) {
        is FloatArray -> v
        is Array<*> -> if (v.isEmpty()) null else firstFloats(v[0])
        else -> null
    }
}

/** Streaming linear resampler with a light low-pass in front when going down. */
class Resampler(inRate: Int, outRate: Int) {
    private val step = inRate.toDouble() / outRate
    private val a = if (outRate < inRate) (1.0 - exp(-2.0 * PI * 0.45 * outRate / inRate)).toFloat() else 1f
    private var pos = 0.0
    private var last = 0f
    private var lp = 0f

    /** Returns how many samples were written to dst. */
    fun process(src: FloatArray, off: Int, n: Int, dst: FloatArray): Int {
        var count = 0
        for (i in off until off + n) {
            lp += a * (src[i] - lp)
            val x = lp
            while (pos < 1.0 && count < dst.size) {
                dst[count++] = last + (x - last) * pos.toFloat()
                pos += step
            }
            pos -= 1.0
            last = x
        }
        return count
    }
}

private class FloatQueue {
    private var a = FloatArray(8192)
    private var h = 0
    private var t = 0
    val size get() = t - h

    fun push(s: FloatArray, n: Int) {
        if (t + n > a.size) {
            val sz = t - h
            val b = if (sz + n > a.size) FloatArray(max(a.size * 2, sz + n)) else a
            System.arraycopy(a, h, b, 0, sz)
            a = b
            h = 0
            t = sz
        }
        System.arraycopy(s, 0, a, t, n)
        t += n
    }

    fun pop(d: FloatArray, n: Int) {
        System.arraycopy(a, h, d, 0, n)
        h += n
        if (h == t) {
            h = 0
            t = 0
        }
    }
}
