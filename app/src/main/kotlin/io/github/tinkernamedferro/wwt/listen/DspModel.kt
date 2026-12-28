package io.github.tinkernamedferro.wwt.listen

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.tensorflow.lite.Interpreter
import wwt.frontend.MicroFrontend
import wwt.model.Spec

/**
 * Runs the exported streaming model exactly as the DSP path does: the same
 * front-end, the same int8 model, one probability every 30 ms.
 */
class DspModel(file: File) : AutoCloseable {
    private val interpreter = Interpreter(
        ByteBuffer.allocateDirect(file.length().toInt()).order(ByteOrder.nativeOrder()).put(file.readBytes()),
    )
    private val frontend = MicroFrontend()
    private val stride: Int
    private val input: ByteBuffer
    private val output = ByteBuffer.allocateDirect(1)
    private val inScale: Float
    private val inZero: Int
    private val outScale: Float
    private val outZero: Int
    private var filled = 0

    init {
        val tensor = interpreter.getInputTensor(0)
        val shape = tensor.shape()
        require(shape.size == 3 && shape[2] == Spec.FEATURES) { "not a microWakeWord streaming model" }
        stride = shape[1]
        input = ByteBuffer.allocateDirect(stride * Spec.FEATURES)
        inScale = tensor.quantizationParams().scale
        inZero = tensor.quantizationParams().zeroPoint
        outScale = interpreter.getOutputTensor(0).quantizationParams().scale
        outZero = interpreter.getOutputTensor(0).quantizationParams().zeroPoint
    }

    fun process(samples: ShortArray, count: Int, probability: (Float) -> Unit) {
        frontend.process(samples, 0, count) { frame ->
            for (v in frame) {
                val q = Math.round(v * MicroFrontend.FLOAT_SCALE / inScale) + inZero
                input.put(filled++, q.coerceIn(-128, 127).toByte())
            }
            if (filled == stride * Spec.FEATURES) {
                filled = 0
                input.rewind()
                output.rewind()
                interpreter.run(input, output)
                probability(((output.get(0).toInt() and 0xFF) - outZero) * outScale)
            }
        }
    }

    override fun close() = interpreter.close()
}
