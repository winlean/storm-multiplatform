@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.storm.kotysa

import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.driver.MultiDriverTest
import com.zxhhyj.storm.driver.TestDriver
import com.zxhhyj.storm.schema.ddl.IfNotExists
import com.zxhhyj.storm.schema.ddl.createTable
import com.zxhhyj.storm.crud.insert as txInsert

abstract class KotysaTestBase : MultiDriverTest() {

    protected fun TestDriver.openKotysaDb(): ReadWriteDatabase = openDb(
        version = 1,
        onDatabaseCreate = {
            execSQL(KotysaRoles createTable IfNotExists)
            execSQL(KotysaUsers createTable IfNotExists)
            execSQL(KotysaCompanies createTable IfNotExists)
        }
    )

    protected suspend fun ReadWriteDatabase.seed() {
        transaction {
            for (role in KotysaSample.roles) {
                txInsert(KotysaRoles) {
                    this[KotysaRoles.id] = role.id
                    this[KotysaRoles.label] = role.label
                }
            }
            for (user in KotysaSample.users) {
                txInsert(KotysaUsers) {
                    this[KotysaUsers.id] = user.id
                    this[KotysaUsers.firstname] = user.firstname
                    this[KotysaUsers.lastname] = user.lastname
                    this[KotysaUsers.isAdmin] = user.isAdmin
                    this[KotysaUsers.roleId] = user.roleId
                    this[KotysaUsers.companyId] = user.companyId
                    this[KotysaUsers.alias] = user.alias
                }
            }
            for (company in KotysaSample.companies) {
                txInsert(KotysaCompanies) {
                    this[KotysaCompanies.id] = company.id
                    this[KotysaCompanies.name] = company.name
                    this[KotysaCompanies.country] = company.country
                }
            }
        }
    }
}
