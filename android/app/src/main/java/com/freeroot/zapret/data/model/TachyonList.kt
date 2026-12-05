package com.freeroot.zapret.data.model

data class TachyonList(
    val id: String,
    val name: String,
    val category: String,
    val itemCount: Int,
    val isEnabled: Boolean = true,
    val domains: List<String> = emptyList(),
    val ips: List<String> = emptyList(),
    val isCustomImport: Boolean = false,
    val lastUpdated: Long = System.currentTimeMillis()
)
