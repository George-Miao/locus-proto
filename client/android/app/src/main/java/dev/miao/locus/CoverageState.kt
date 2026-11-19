package dev.miao.locus

internal sealed interface CoverageState {
    data object Updating : CoverageState
    data class Ready(val bounds: Pair<Double, Double>, val legacy: Boolean) : CoverageState
    data class Failed(val message: String) : CoverageState
}
