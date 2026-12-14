package app.koma.reader.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Process
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

internal object Onnx {
    private val env by lazy { OrtEnvironment.getEnvironment() }

    /** When true (background eco mode), caps ONNX threads to 1–2 and runs inference at BACKGROUND thread priority. */
    @Volatile var backgroundEco: Boolean = false

    internal inline fun <R> withEcoPriority(eco: Boolean = backgroundEco, block: () -> R): R {
        if (!eco) return block()
        val prev = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        if (prev != null) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        }
        return try {
            block()
        } finally {
            if (prev != null) {
                runCatching { Process.setThreadPriority(prev) }
            }
        }
    }

    /** Detect big/performance CPU cores from sysfs; fall back to 4 threads. */
    fun perfThreads(): Int {
        val freqs = runCatching {
            File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
                ?.mapNotNull { dir ->
                    File(dir, "cpufreq/cpuinfo_max_freq").takeIf { it.canRead() }
                        ?.readText()?.trim()?.toLongOrNull()
                }.orEmpty()
        }.getOrDefault(emptyList())
        if (freqs.isNotEmpty()) {
            val peak = freqs.max()
            val perf = freqs.count { it >= peak * 65L / 100L }
            return perf.coerceIn(2, 4)
        }
        return Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    }

    fun open(file: File, backgroundEco: Boolean = this.backgroundEco): OrtSession = withEcoPriority(backgroundEco) {
        OrtSession.SessionOptions().use { options ->
            val large = file.name.endsWith("_model_quantized.onnx")
            val perf = perfThreads()
            val threads = if (backgroundEco) (perf / 2).coerceIn(1, 2) else perf
            options.setOptimizationLevel(
                if (large) OrtSession.SessionOptions.OptLevel.BASIC_OPT else OrtSession.SessionOptions.OptLevel.ALL_OPT
            )
            // Disable sticky CPU memory arenas so native OCR buffers return to the OS immediately on close()
            // instead of stacking +0.8–1.5 GB RSS alongside a warm 3–4 GB LLM.
            options.setCPUArenaAllocator(false)
            options.setMemoryPatternOptimization(false)
            options.setIntraOpNumThreads(threads)
            options.setInterOpNumThreads(1)
            if (large) {
                options.addConfigEntry("session.disable_prepacking", "1")
            } else {
                runCatching {
                    options.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
            }
            env.createSession(file.path, options)
        }
    }

    fun floats(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun image(buffer: FloatBuffer, size: Int): OnnxTensor =
        OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, size.toLong(), size.toLong()))

    fun tokens(ids: LongArray): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong()))

    fun hidden(data: FloatArray, length: Int): OnnxTensor =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, length.toLong(), 1024))

    /**
     * A single reusable direct buffer for logits avoids a full Java heap copy
     * of every previous timestep on each decoder call.
     */
    class Greedy(private val session: OrtSession, private val vocab: Int, private val limit: Int) {
        private val buffer = floats(vocab * limit)

        suspend fun decode(
            inputs: Map<String, OnnxTensor>, prefix: LongArray, eos: Long
        ): List<Int> {
            val sequence = prefix.copyOf(limit)
            val answer = mutableListOf<Int>()
            var lastToken = -1
            var repeatRun = 0
            for (length in prefix.size..limit) {
                currentCoroutineContext().ensureActive()
                val view = buffer.duplicate()
                view.limit(length * vocab)
                val shape = longArrayOf(1, length.toLong(), vocab.toLong())
                OnnxTensor.createTensor(env, view, shape).use { result ->
                    tokens(sequence.copyOf(length)).use { ids ->
                        withEcoPriority {
                            session.run(inputs + ("input_ids" to ids), mapOf("logits" to result)).close()
                        }
                    }
                }
                val start = (length - 1) * vocab
                var winner = 0
                var best = buffer.get(start)
                for (id in 1 until vocab) {
                    val value = buffer.get(start + id)
                    if (value > best) {
                        best = value
                        winner = id
                    }
                }
                if (winner.toLong() == eos) return answer
                if (winner == lastToken) {
                    if (++repeatRun >= 8) return answer
                } else {
                    lastToken = winner
                    repeatRun = 1
                }
                if (length >= limit) return answer
                sequence[length] = winner.toLong()
                answer.add(winner)
            }
            return answer
        }
    }
}

