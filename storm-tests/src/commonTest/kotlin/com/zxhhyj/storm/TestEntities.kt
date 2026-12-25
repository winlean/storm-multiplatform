package com.zxhhyj.storm

import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.autoincrement
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar

object AutoincTable : Table("t_autoinc") {
    val id = long("id").primaryKey().autoincrement()
    val name = varchar("name")
}
