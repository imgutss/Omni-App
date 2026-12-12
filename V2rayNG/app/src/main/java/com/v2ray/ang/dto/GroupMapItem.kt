package com.v2ray.ang.dto

import com.v2ray.ang.dto.entities.SubscriptionUsageInfo

data class GroupMapItem(
    var id: String,
    var remarks: String,
    /** What the subscription said about its traffic; shown on the group's card, as far as it was said. */
    var usageInfo: SubscriptionUsageInfo? = null,
)
