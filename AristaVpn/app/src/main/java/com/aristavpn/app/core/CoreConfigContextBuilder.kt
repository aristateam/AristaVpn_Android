package com.aristavpn.app.core

import android.content.Context
import com.aristavpn.app.AppConfig
import com.aristavpn.app.dto.CoreConfigContext
import com.aristavpn.app.dto.entities.ProfileEntry
import com.aristavpn.app.dto.entities.ProfileItem
import com.aristavpn.app.enums.BalancerStrategyType
import com.aristavpn.app.enums.CoreResolvedType
import com.aristavpn.app.enums.EConfigType
import com.aristavpn.app.extension.isComplexType
import com.aristavpn.app.extension.isNotNullEmpty
import com.aristavpn.app.handler.MmkvManager
import com.aristavpn.app.core.sni.SniBypassEligibility
import com.aristavpn.app.handler.SettingsManager
import com.aristavpn.app.util.LogUtil
import com.aristavpn.app.util.Utils

/**
 * Build runtime context from the selected profile.
 *
 * All outbound type analysis is completed here for both the selected profile
 * and routing targets. Custom profiles are returned immediately without
 * entering the normal analysis flow.
 */
object CoreConfigContextBuilder {

    /**
     * Load one profile and produce a fully analyzed context.
     *
     * Null is returned only when the selected profile cannot be loaded.
     */
    fun build(context: Context, guid: String): CoreConfigContext? {
        val config = MmkvManager.decodeServerConfig(guid) ?: return null

        // CUSTOM: return immediately — CoreConfigManager handles this path on its own.
        if (config.configType == EConfigType.CUSTOM) {
            return CoreConfigContext(context = context, guid = guid, isCustom = true)
        }

        // Step 1: Resolve the main outbound (always tag = TAG_PROXY).
        val primaryResolvedOutbound = resolveSniBypassOutbound(guid, config)
            ?: resolveOutbound(AppConfig.TAG_PROXY, ProfileEntry(guid, config)) ?: run {
            LogUtil.e(AppConfig.TAG, "Failed to resolve main outbound for '${config.remarks}'")
            return null
        }

        // Step 2: Resolve all non-builtin routing outbound tags.
        val routingResolvedOutbounds = resolveRoutingOutbounds()
        val resolvedOutbounds = listOf(primaryResolvedOutbound) + routingResolvedOutbounds
        val fallbackResolvedOutbounds = resolveFallbackOutbounds(resolvedOutbounds)
        val routingDomainRules = collectRoutingDomainRulesForDns()
        val routingRegion = calculateRoutingRegionForDns()

        return CoreConfigContext(
            context = context,
            guid = guid,
            routingRegion = routingRegion,
            resolvedOutbounds = resolvedOutbounds + fallbackResolvedOutbounds,
            routingDomainRules = routingDomainRules,
        )
    }

    internal fun getSniBypassCandidates(guid: String, selected: ProfileItem): List<ProfileEntry> {
        if (selected.configType == EConfigType.CUSTOM || selected.configType == EConfigType.PROXYCHAIN) return emptyList()
        if (!selected.browserDialerMode.isNullOrBlank()) return emptyList()
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_FRAGMENT_ENABLED, false)) return emptyList()
        if (hasProxyChain(ProfileEntry(guid, selected))) return emptyList()

        val candidateEntries = if (selected.configType == EConfigType.POLICYGROUP) {
            resolvePolicyGroupEntries(ProfileEntry(guid, selected))
        } else {
            val allEntries = MmkvManager.decodeAllServerList()
                .asSequence()
                .distinct()
                .mapNotNull { candidateGuid ->
                    MmkvManager.decodeServerConfig(candidateGuid)?.let { ProfileEntry(candidateGuid, it) }
                }
                .toList()
            SniBypassEligibility.selectSubscriptionCandidates(guid, selected, allEntries)
                .filter {
                    if (!it.profile.server.isNotNullEmpty()) return@filter false
                    Utils.isPureIpAddress(it.profile.server!!) || Utils.isValidUrl(it.profile.server!!)
                }
        }

        return candidateEntries.filter {
            !hasProxyChain(it) && SniBypassEligibility.isCompatible(it.profile)
        }
    }

    private fun resolveSniBypassOutbound(guid: String, selected: ProfileItem): CoreConfigContext.ResolvedOutbound? {
        if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_SNI_BYPASS_ENABLED, false)) return null
        val compatibleEntries = getSniBypassCandidates(guid, selected)
        if (compatibleEntries.isEmpty()) {
            LogUtil.w(AppConfig.TAG, "SNI Bypass is enabled but no compatible TLS/TCP profile was found")
            return null
        }

        if (compatibleEntries.size == 1) {
            val entry = compatibleEntries.first()
            return CoreConfigContext.ResolvedOutbound(
                tag = AppConfig.TAG_PROXY,
                entry = entry,
                resolvedEntries = listOf(entry),
                resolvedType = CoreConfigContext.ResolvedType.NORMAL
            )
        }

        val automaticGroup = ProfileItem.create(EConfigType.POLICYGROUP).apply {
            remarks = "SNI Bypass Auto"
            policyGroupTestOutbounds = true
            policyGroupSubscriptionId = selected.policyGroupSubscriptionId ?: selected.subscriptionId
            policyGroupFilter = ""
        }
        return CoreConfigContext.ResolvedOutbound(
            tag = AppConfig.TAG_PROXY,
            entry = ProfileEntry(guid, automaticGroup),
            resolvedEntries = compatibleEntries,
            resolvedType = CoreConfigContext.ResolvedType.POLICYGROUP
        )
    }

    private fun resolveProxyChainEntriesFromGroup(entry: ProfileEntry): List<ProfileEntry> {
        if (entry.profile.subscriptionId.isEmpty()) {
            return listOf(entry)
        }

        try {
            val subItem = MmkvManager.decodeSubscription(entry.profile.subscriptionId) ?: return listOf(entry)
            val resolved = mutableListOf<ProfileEntry>()
            SettingsManager.getProfileEntryViaRemarks(subItem.nextProfile)?.let { resolved.add(it) }
            resolved.add(entry)
            SettingsManager.getProfileEntryViaRemarks(subItem.prevProfile)?.let { resolved.add(it) }
            return resolved
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to resolve proxy chain from group for '${entry.profile.remarks}'", e)
            return listOf(entry)
        }
    }

    /**
     * Collect enabled routing domain rules in original order for DNS segmentation.
     *
     * outbounds are normalized into three tags only: proxy / direct / block.
     */
    private fun collectRoutingDomainRulesForDns(): List<CoreConfigContext.RoutingDomainRule> {
        val rulesetItems = MmkvManager.decodeRoutingRulesets() ?: return emptyList()
        val result = mutableListOf<CoreConfigContext.RoutingDomainRule>()

        rulesetItems
            .asSequence()
            .filter { it.appliesToAllApps }
            .filter { !it.domain.isNullOrEmpty() }
            .forEach { rule ->
                val normalizedOutboundTag = when (rule.outboundTag) {
                    AppConfig.TAG_DIRECT -> AppConfig.TAG_DIRECT
                    AppConfig.TAG_BLOCKED -> AppConfig.TAG_BLOCKED
                    else -> AppConfig.TAG_PROXY
                }
                result.add(
                    CoreConfigContext.RoutingDomainRule(
                        domain = rule.domain.orEmpty(),
                        outboundTag = normalizedOutboundTag
                    )
                )
            }

        return result
    }

    private fun calculateRoutingRegionForDns(): String? {
        val rulesetItems = MmkvManager.decodeRoutingRulesets()?.filter { it.appliesToAllApps } ?: return null
        if (rulesetItems.size < 2) {
            return null
        }

        val (secondLast, last) = rulesetItems.takeLast(2).let {
            it.getOrNull(0) to it.getOrNull(1)
        }
        if (secondLast?.outboundTag != AppConfig.TAG_DIRECT
            || last?.outboundTag != AppConfig.TAG_DIRECT
        ) {
            return null
        }
        val secondLastValue = secondLast.ip?.takeIf { it.size == 1 && it[0].startsWith("geoip:") }?.get(0)?.substringAfter("geoip:")
        val lastValue = last.domain?.takeIf { it.size == 1 && it[0].startsWith("geosite:") }?.get(0)?.substringAfter("geosite:")
        val region = if (secondLastValue != null && lastValue != null) {
            if (secondLastValue == lastValue) {
                secondLastValue
            } else {
                null
            }
        } else {
            null
        }
        return region
    }

    /**
     * Resolve and collect fallback outbounds from all POLICYGROUP nodes.
     *
     * Fallback targets must not overlap with already resolved tags or builtin tags.
     */
    private fun resolveFallbackOutbounds(resolvedOutbounds: List<CoreConfigContext.ResolvedOutbound>): List<CoreConfigContext.ResolvedOutbound> {
        return resolvedOutbounds
            .asSequence()
            .filter { it.resolvedType == CoreResolvedType.POLICYGROUP }
            .filter { BalancerStrategyType.from(it.entry.profile.policyGroupType).supportsObservatory && it.entry.profile.policyGroupTestOutbounds != false }
            .mapNotNull { it.entry.profile.policyGroupFallbackTag }
            .filter { it !in AppConfig.BUILTIN_OUTBOUND_TAGS && resolvedOutbounds.none { outbound -> outbound.tag == it } }
            .distinct()
            .mapNotNull { tag ->
                SettingsManager.getProfileEntryViaRemarks(tag)
                    ?.takeUnless { it.profile.configType == EConfigType.CUSTOM || it.profile.configType == EConfigType.POLICYGROUP }
                    ?.let { resolveOutbound(tag, it) }
            }
            .toList()
    }
}
