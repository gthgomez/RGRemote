package com.rgremote.app.network

internal fun normalizedUnicastMac(address: String?): String? {
    val hex = address?.trim()?.replace(":", "")?.replace("-", "") ?: return null
    if (!hex.matches(Regex("[0-9a-fA-F]{12}"))) return null
    if (hex.all { it == '0' } || (hex.substring(0, 2).toInt(16) and 1) != 0) return null
    return hex.lowercase()
}

internal fun matchesSavedMac(
    savedWifi: String?, savedEthernet: String?,
    reportedWifi: String?, reportedEthernet: String?,
): Boolean {
    val comparable = listOf(savedWifi to reportedWifi, savedEthernet to reportedEthernet)
        .mapNotNull { (saved, reported) ->
            val expected = normalizedUnicastMac(saved) ?: return@mapNotNull null
            val observed = normalizedUnicastMac(reported) ?: return@mapNotNull null
            expected == observed
        }
    return comparable.isNotEmpty() && comparable.all { it }
}
