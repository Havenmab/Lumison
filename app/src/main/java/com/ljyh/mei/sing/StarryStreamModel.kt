package com.ljyh.mei.sing

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import timber.log.Timber

/**
 * LiteRT/TFLite session for StarryStream v1 (bottleneck mixed INT8).
 *
 * The model is an explicit state graph: 10 inputs (stft + 9 states), 11 outputs
 * (vocals_stft + vocal_prob + 9 new states). States are bound positionally
 * (matching the export wrapper's parameter order):
 * in_delay, s1, s2, s3, bn_conv, bn_gru, la_k, la_v, la_valid.
 * They must be carried across blocks; [reset] zeroes all states and is called on
 * seek / track change / flush / re-entering separation.
 */
internal class StarryStreamModel(
    modelFile: File,
    threads: Int = DEFAULT_THREADS,
) : AutoCloseable {
    private val interpreter: Interpreter = Interpreter(
        modelFile,
        Interpreter.Options().apply {
            setNumThreads(threads.coerceAtLeast(1))
            setUseXNNPACK(true)
        },
    )

    private val stateSizes: IntArray
    private val statesA: Array<ByteBuffer>
    private val statesB: Array<ByteBuffer>
    private val stft: ByteBuffer = directBuffer(StarryStreamDsp.INPUT_SIZE)
    private val outVocals: ByteBuffer = directBuffer(StarryStreamDsp.OUTPUT_SIZE)
    private val outProb: ByteBuffer = directBuffer(VOCAL_PROB_SIZE)
    private val zeroScratch: FloatArray
    private val inputs: Array<Any> = Array(INPUT_COUNT) { stft }
    private val outputs: MutableMap<Int, Any> = HashMap()
    private var useA = true

    init {
        interpreter.allocateTensors()
        require(interpreter.inputTensorCount == INPUT_COUNT) {
            "StarryStream expects $INPUT_COUNT inputs, got ${interpreter.inputTensorCount}"
        }
        require(interpreter.outputTensorCount == OUTPUT_COUNT) {
            "StarryStream expects $OUTPUT_COUNT outputs, got ${interpreter.outputTensorCount}"
        }
        for (i in 0 until INPUT_COUNT) {
            verifyTensor(interpreter.getInputTensor(i), INPUT_SHAPES[i], "input $i")
        }
        for (i in 0 until OUTPUT_COUNT) {
            verifyTensor(interpreter.getOutputTensor(i), OUTPUT_SHAPES[i], "output $i")
        }
        stateSizes = IntArray(STATE_COUNT) { product(STATE_SHAPES[it]) }
        statesA = Array(STATE_COUNT) { directBuffer(stateSizes[it]) }
        statesB = Array(STATE_COUNT) { directBuffer(stateSizes[it]) }
        zeroScratch = FloatArray(stateSizes.maxOrNull() ?: 1)
        Timber.tag(TAG).d(
            "StarryStream session ready: %s, %d states, %d state floats, threads=%d",
            modelFile.name, STATE_COUNT, stateSizes.sum(), threads,
        )
    }

    /**
     * One spectrum block -> one vocal spectrum block. Arrays must be at least
     * [StarryStreamDsp.INPUT_SIZE] / [StarryStreamDsp.OUTPUT_SIZE] long.
     */
    fun process(spectralIn: FloatArray, spectralOut: FloatArray) {
        require(spectralIn.size >= StarryStreamDsp.INPUT_SIZE) { "Input tensor too small" }
        require(spectralOut.size >= StarryStreamDsp.OUTPUT_SIZE) { "Output tensor too small" }
        copyFloats(spectralIn, stft, StarryStreamDsp.INPUT_SIZE)
        val current = if (useA) statesA else statesB
        val next = if (useA) statesB else statesA
        inputs[0] = rewind(stft)
        for (i in 0 until STATE_COUNT) inputs[1 + i] = rewind(current[i])
        clear(outVocals)
        clear(outProb)
        outputs[0] = outVocals
        outputs[1] = outProb
        for (i in 0 until STATE_COUNT) outputs[2 + i] = clear(next[i])
        interpreter.runForMultipleInputsOutputs(inputs, outputs)
        readFloats(outVocals, spectralOut, StarryStreamDsp.OUTPUT_SIZE)
        useA = !useA
    }

    /** Zero all recurrent states: called on seek, track change, flush, and re-entering separation. */
    fun reset() {
        Arrays.fill(zeroScratch, 0f)
        for (buffer in statesA) zeroBuffer(buffer)
        for (buffer in statesB) zeroBuffer(buffer)
        useA = true
    }

    override fun close() {
        interpreter.close()
    }

    private fun zeroBuffer(buffer: ByteBuffer) {
        val dup = buffer.duplicate().order(NATIVE_ORDER)
        dup.clear()
        dup.asFloatBuffer().put(zeroScratch, 0, buffer.capacity() / Float.SIZE_BYTES)
    }

    private fun verifyTensor(tensor: Tensor, expected: IntArray, label: String) {
        require(tensor.dataType() == DataType.FLOAT32) { "$label dtype ${tensor.dataType()} != FLOAT32" }
        require(tensor.shape().contentEquals(expected)) {
            "$label shape ${tensor.shape().contentToString()} != ${expected.contentToString()}"
        }
    }

    private fun copyFloats(src: FloatArray, dst: ByteBuffer, count: Int) {
        val dup = dst.duplicate().order(NATIVE_ORDER)
        dup.clear()
        dup.asFloatBuffer().put(src, 0, count)
    }

    private fun readFloats(src: ByteBuffer, dst: FloatArray, count: Int) {
        val dup = src.duplicate().order(NATIVE_ORDER)
        dup.clear()
        dup.asFloatBuffer().get(dst, 0, count)
    }

    private fun rewind(buffer: ByteBuffer): ByteBuffer {
        buffer.position(0)
        buffer.limit(buffer.capacity())
        return buffer
    }

    private fun clear(buffer: ByteBuffer): ByteBuffer {
        buffer.clear()
        return buffer
    }

    private companion object {
        const val TAG = "StarryStreamModel"
        const val DEFAULT_THREADS = 1
        const val STATE_COUNT = 9
        const val INPUT_COUNT = 10
        const val OUTPUT_COUNT = 11
        const val VOCAL_PROB_SIZE = 2
        val NATIVE_ORDER: ByteOrder = ByteOrder.nativeOrder()

        val STATE_SHAPES = arrayOf(
            intArrayOf(1, 12, 2080),
            intArrayOf(1, 4, 768, 32),
            intArrayOf(1, 4, 352, 64),
            intArrayOf(1, 4, 96, 192),
            intArrayOf(1, 32, 96, 192),
            intArrayOf(1, 8, 96, 192),
            intArrayOf(1, 384, 64, 64),
            intArrayOf(1, 384, 64, 64),
            intArrayOf(1, 1, 1, 64),
        )
        val STFT_SHAPE = intArrayOf(1, 4, 2049, 2)
        val INPUT_SHAPES = arrayOf(STFT_SHAPE) + STATE_SHAPES
        val OUTPUT_SHAPES = arrayOf(STFT_SHAPE, intArrayOf(1, 1, 2)) + STATE_SHAPES

        fun directBuffer(floats: Int): ByteBuffer =
            ByteBuffer.allocateDirect(floats * Float.SIZE_BYTES).order(NATIVE_ORDER)

        fun product(shape: IntArray): Int {
            var n = 1
            for (dim in shape) n *= dim
            return n
        }
    }
}
