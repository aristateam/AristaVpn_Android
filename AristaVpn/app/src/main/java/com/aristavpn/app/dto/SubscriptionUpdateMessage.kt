package com.aristavpn.app.dto

import java.io.Serializable

data class SubscriptionUpdateMessage(
    val key: Int,
    val forcedUpdate: Boolean,
    val subIds: List<String> = listOf(),
    val requestId: String? = null,
    val reconnectIfRunning: Boolean = false,
    val selectedOnly: Boolean = false,
    val selectFirstSortedNode: Boolean = false
) : Serializable
