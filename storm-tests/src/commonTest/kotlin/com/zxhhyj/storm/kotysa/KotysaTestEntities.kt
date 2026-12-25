@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.varchar

object KotysaRoles : Table("kotysa_roles") {
    val id = int("id").primaryKey().autoincrement()
    val label = varchar("label").unique()
}

object KotysaUsers : Table("kotysa_users") {
    val id = int("id").primaryKey().autoincrement()
    val firstname = varchar("firstname")
    val lastname = varchar("lastname")
    val isAdmin = boolean("is_admin")
    val roleId = int("role_id")
    val companyId = int("company_id").nullable()
    val alias = varchar("alias").nullable()
}

object KotysaCompanies : Table("kotysa_companies") {
    val id = int("id").primaryKey().autoincrement()
    val name = varchar("name")
    val country = varchar("country").nullable()
}

data class KotysaRole(
    val id: Int,
    val label: String,
)

data class KotysaUser(
    val id: Int,
    val firstname: String,
    val lastname: String,
    val isAdmin: Boolean,
    val roleId: Int,
    val companyId: Int? = null,
    val alias: String? = null,
)

data class KotysaCompany(
    val id: Int,
    val name: String,
    val country: String? = null,
)

object KotysaSample {
    val roleUser = KotysaRole(1, "user")
    val roleAdmin = KotysaRole(2, "admin")
    val roleGod = KotysaRole(3, "god")

    val companyApple = KotysaCompany(1, "Apple")
    val companyGoogle = KotysaCompany(2, "Google")

    val userJdoe = KotysaUser(1, "John", "Doe", isAdmin = false, roleId = 1)
    val userBboss = KotysaUser(2, "Big", "Boss", isAdmin = true, roleId = 2)
    val userJwayne = KotysaUser(3, "John", "Wayne", isAdmin = false, roleId = 1, alias = "jw")
    val userDduck = KotysaUser(4, "Donald", "Duck", isAdmin = false, roleId = 1, companyId = 1)
    val userBwall = KotysaUser(5, "Bryan", "Wall", isAdmin = false, roleId = 1, companyId = 2)

    val roles: List<KotysaRole> = listOf(roleUser, roleAdmin, roleGod)
    val users: List<KotysaUser> = listOf(userJdoe, userBboss, userJwayne, userDduck, userBwall)
    val companies: List<KotysaCompany> = listOf(companyApple, companyGoogle)
}
