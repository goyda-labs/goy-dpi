package com.freeroot.zapret.data.model

enum class SplitTunnelMode {
    ALL_APPS,         // Раздельное туннелирование выключено (все приложения идут через VPN)
    ONLY_SELECTED,    // Только выбранные приложения идут через VPN (Inclusive)
    EXCLUDE_SELECTED  // Все кроме выбранных идут через VPN (Exclusive)
}
