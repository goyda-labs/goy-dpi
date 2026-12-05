package com.freeroot.zapret.data.repository

import com.freeroot.zapret.data.local.dao.RoutingRuleDao
import com.freeroot.zapret.data.local.entity.RoutingRuleEntity
import com.freeroot.zapret.data.model.RoutingRule
import com.freeroot.zapret.data.model.RuleTarget
import com.freeroot.zapret.data.model.RuleType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

interface RoutingRuleRepository {
    fun getAllRules(): Flow<List<RoutingRule>>
    suspend fun saveRule(rule: RoutingRule)
    suspend fun deleteRule(id: String)
    suspend fun initDefaultRulesIfEmpty()
}

class RoutingRuleRepositoryImpl(
    private val dao: RoutingRuleDao
) : RoutingRuleRepository {

    override fun getAllRules(): Flow<List<RoutingRule>> {
        return dao.getAllRules().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override suspend fun saveRule(rule: RoutingRule) {
        dao.insertOrUpdate(RoutingRuleEntity.fromDomain(rule))
    }

    override suspend fun deleteRule(id: String) {
        dao.deleteById(id)
    }

    override suspend fun initDefaultRulesIfEmpty() {
        val defaultRules = listOf(
            RoutingRule(
                id = "rule_yt",
                pattern = "youtube.com",
                type = RuleType.DOMAIN,
                target = RuleTarget.BYEDPI,
                isEnabled = true
            ),
            RoutingRule(
                id = "rule_discord",
                pattern = "discord.com",
                type = RuleType.DOMAIN,
                target = RuleTarget.BYEDPI,
                isEnabled = true
            ),
            RoutingRule(
                id = "rule_discord_gg",
                pattern = "discord.gg",
                type = RuleType.DOMAIN,
                target = RuleTarget.BYEDPI,
                isEnabled = true
            ),
            RoutingRule(
                id = "rule_chatgpt",
                pattern = "chatgpt.com",
                type = RuleType.DOMAIN,
                target = RuleTarget.WARP,
                isEnabled = true
            ),
            RoutingRule(
                id = "rule_claude",
                pattern = "claude.ai",
                type = RuleType.DOMAIN,
                target = RuleTarget.WARP,
                isEnabled = true
            ),
            RoutingRule(
                id = "rule_telegram_dc",
                pattern = "149.154.160.0/20",
                type = RuleType.CIDR,
                target = RuleTarget.DIRECT,
                isEnabled = true
            ),
            RoutingRule(
                id = "rule_cf_dns",
                pattern = "1.1.1.1",
                type = RuleType.IP,
                target = RuleTarget.DIRECT,
                isEnabled = true
            )
        )
        dao.insertAll(defaultRules.map { RoutingRuleEntity.fromDomain(it) })
    }
}
