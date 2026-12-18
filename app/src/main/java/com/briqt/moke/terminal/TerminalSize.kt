package com.briqt.moke.terminal

/** Keep the newest viewport while a transport is still connecting. */
internal data class TerminalSize(
    val columns: Int,
    val rows: Int,
    val cellWidthPixels: Int,
    val cellHeightPixels: Int,
)
