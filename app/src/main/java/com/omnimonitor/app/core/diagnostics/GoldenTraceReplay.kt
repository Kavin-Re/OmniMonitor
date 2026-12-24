package com.omnimonitor.app.core.diagnostics

data class GoldenTraceStep(
    val label: String,
    val expectedPositive: Boolean,
    val predictedPositive: Boolean
)

data class ReplayMetrics(
    val truePositives: Int,
    val falsePositives: Int,
    val falseNegatives: Int,
    val precision: Double,
    val recall: Double
)

object GoldenTraceReplay {
    fun evaluate(steps: List<GoldenTraceStep>): ReplayMetrics {
        val tp = steps.count { it.expectedPositive && it.predictedPositive }
        val fp = steps.count { !it.expectedPositive && it.predictedPositive }
        val fn = steps.count { it.expectedPositive && !it.predictedPositive }
        val precision = if (tp + fp == 0) 1.0 else tp.toDouble() / (tp + fp)
        val recall = if (tp + fn == 0) 1.0 else tp.toDouble() / (tp + fn)
        return ReplayMetrics(tp, fp, fn, precision, recall)
    }
}
