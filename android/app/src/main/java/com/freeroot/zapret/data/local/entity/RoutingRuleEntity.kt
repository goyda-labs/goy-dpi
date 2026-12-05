package com.freeroot.zapret.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.freeroot.zapret.data.model.RoutingRule
import com.freeroot.zapret.data.model.RuleTarget
import com.freeroot.zapret.data.model.RuleType

@Entity(tableName = "routing_rules")
data class RoutingRuleEntity(
    @PrimaryKey
    val id: String,
    val pattern: String,
    val type: String,
    val target: String,
    val isEnabled: Boolean
) {
    fun toDomain(): RoutingRule {
        val parsedType = try { RuleType.valueOf(type) } catch (_: Exception) { RuleType.DOMAIN }
        val parsedTarget = try { RuleTarget.valueOf(target) } catch (_: Exception) { RuleTarget.BYEDPI }
        return RoutingRule(
            id = id,
            pattern = pattern,
            type = parsedType,
            target = parsedTarget,
            isEnabled = isEnabled
        )
    }

    companion object {
        fun fromDomain(rule: RoutingRule): RoutingRuleEntity {
            return RoutingRuleEntity(
                id = rule.id,
                pattern = rule.pattern,
                type = rule.type.name,
                target = rule.target.name,
                isEnabled = rule.isEnabled
            )
        }
    }
}
