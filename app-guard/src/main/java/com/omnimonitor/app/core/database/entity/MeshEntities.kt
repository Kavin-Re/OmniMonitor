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
    primaryKeys = ["tokenId", "targetPeerId"],
    indices = [Index(value = ["kind", "status"])]
)
data class MeshOutboxEntity(
    /** Derived from the token, so queueing the same token twice keeps one row for each receiver. */
    val tokenId: String,
    /** The pairing, or [ChildPhone.peerId] of the one phone that has to confirm this row. */
    val targetPeerId: String,
    val kind: String,
    val payload: String,
    val createdAtUtc: Long,
    val expiresAtUtc: Long,
    val status: String = QUEUED,
    val relayed: Boolean = false
) {
    companion object {
        /** The parent gave a newer command about the same thing, so this one was not needed any more. */
        const val SUPERSEDED = "SUPERSEDED"
        const val KIND_COMMAND = "COMMAND"
        const val KIND_REQUEST = "REQUEST"
        const val KIND_STATUS = "STATUS"
        /** The first version of the status, for a parent phone that does not know the second. */
        const val KIND_OLD_STATUS = "STATUS1"
        const val KIND_APPS = "APPS"
        const val KIND_ACK = "ACK"
        const val KIND_OTHER = "OTHER"

        const val QUEUED = "QUEUED"
        const val DELIVERED = "DELIVERED"
        const val APPLIED = "APPLIED"
        const val REFUSED = "REFUSED"
    }
}
