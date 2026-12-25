package com.example.framescope.capability

data class OptionSupportInfo(
    val isSupported: Boolean,
    val detailText: String? = null,
    val alternativeName: String? = null
)
