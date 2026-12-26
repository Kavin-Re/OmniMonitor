package com.omnimonitor.app.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "device_mesh_peers",
    indices = [Index(value = ["lastSeenUtc"])]
)
data class DeviceMeshPeerEntity(
    @PrimaryKey val peerId: String,
    val displayName: String,
    val role: String,
    val fingerprint: String,
    val lastSeenUtc: Long,
    val lastSyncedCycleKey: String?,
    val status: String
)

@Entity(
    tableName = "mesh_outbox",
    indices = [Index(value = ["sent", "createdAtUtc"])]
)
data class MeshOutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val targetPeerId: String,
    val payload: String,
    val createdAtUtc: Long,
    val attempts: Int = 0,
    val sent: Boolean = false
)
