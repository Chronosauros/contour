package io.github.chronosauros.contour.core

/** Register-matching reconstruction; original coefficient bytes are not guaranteed, or an import error. */
sealed interface DacImport {
    /** [warning]: e.g. the DAC holds a band that needs fitting or editing before it can be sent back. */
    data class Ready(val eq: ImportedEq, val warning: String? = null) : DacImport
    data class Rejected(val issues: List<String>) : DacImport
}
