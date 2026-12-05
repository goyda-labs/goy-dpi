package com.freeroot.zapret.data.model

enum class RuleType {
    DOMAIN,
    IP,
    CIDR
}

enum class RuleTarget {
    WARP,
    BYEDPI,
    DIRECT
}

data class RoutingRule(
    val id: String,
    val pattern: String,
    val type: RuleType,
    val target: RuleTarget,
    val isEnabled: Boolean = true
)
