// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke.terminal

/** The read-only probe is shared with the PC client. Skip SSH banners and reject truncated reports. */
data class HostCheck(
    val system: String,
    val architecture: String,
    val python: String,
    val download: Boolean,
    val discovery: Boolean,
    val issues: List<String>,
) {
    val blocked get() = issues.isNotEmpty()

    companion object {
        private const val MARKER = "__RESUME_HOST_V1__|"
        private val field = Regex("[A-Za-z0-9_.+-]{1,64}")
        fun command(source: String) = "sh -c '" + source.replace("'", "'\\''") + "'"

        fun parse(output: String): HostCheck? {
            val parts = output.lineSequence().lastOrNull { it.startsWith(MARKER) }
                ?.takeIf { it.length < 600 }?.split('|') ?: return null
            if (parts.size != 8 || !parts.slice(1..3).all(field::matches) ||
                parts[4] !in setOf("download", "existing") ||
                parts[5] !in setOf("missing", "update", "ready", "conflict") ||
                parts[6] !in setOf("yes", "no")) return null
            val issues = if (parts[7] == "ok") emptyList() else parts[7].split(',').distinct()
            if (!issues.all(field::matches)) return null
            return HostCheck(parts[1], parts[2], parts[3], parts[4] == "download", parts[6] == "yes", issues)
        }
    }
}
