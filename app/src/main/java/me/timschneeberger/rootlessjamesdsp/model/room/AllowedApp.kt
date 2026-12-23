package me.timschneeberger.rootlessjamesdsp.model.room

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "allowed_apps")
data class AllowedApp(
    @PrimaryKey val uid: Int,
    @ColumnInfo(name = "package_name") val packageName: String?,
    @ColumnInfo(name = "app_name") val appName: String?
) {
    fun toBlockedApp(): BlockedApp = BlockedApp(uid, packageName, appName)
}
