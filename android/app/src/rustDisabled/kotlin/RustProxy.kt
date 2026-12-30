package com.freeroot.zapret.engine.dpi

/** Keep the standard APK independent of the optional Rust AAR. */
internal class RustProxy {
    companion object { const val available = false }
    val port = 0
    fun start(): Unit = error("Сборка без Rust SDK")
    fun running() = false
    fun stop() = Unit
}
