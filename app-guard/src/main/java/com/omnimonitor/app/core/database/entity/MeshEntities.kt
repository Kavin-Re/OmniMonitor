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
    indices = [Index(value = ["kind", "status"])]
)
data class MeshOutboxEntity(
    /** Derived from the token, so queueing the same token twice keeps one row. */
    @PrimaryKey val tokenId: String,
    val targetPeerId: String,
    val kind: String,
    val payload: String,
    val createdAtUtc: Long,
    val expiresAtUtc: Long,
    val status: String = QUEUED,
    val relayed: Boolean = false
) {
    companion object {
        const val KIND_COMMAND = "COMMAND"
        const val KIND_REQUEST = "REQUEST"
        const val KIND_STATUS = "STATUS"
        const val KIND_APPS = "APPS"
        const val KIND_ACK = "ACK"
        const val KIND_OTHER = "OTHER"

        const val QUEUED = "QUEUED"
        const val DELIVERED = "DELIVERED"
        const val APPLIED = "APPLIED"
        const val REFUSED = "REFUSED"
    }
}
