package com.omnimonitor.app.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.omnimonitor.app.core.database.entity.DeviceMeshPeerEntity
import com.omnimonitor.app.core.database.entity.MeshOutboxEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MeshDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPeer(peer: DeviceMeshPeerEntity)

    @Query("SELECT * FROM device_mesh_peers ORDER BY lastSeenUtc DESC")
    fun observePeers(): Flow<List<DeviceMeshPeerEntity>>

    @Query("SELECT * FROM device_mesh_peers ORDER BY lastSeenUtc DESC")
    suspend fun getAllPeers(): List<DeviceMeshPeerEntity>

    @Query("SELECT * FROM device_mesh_peers WHERE peerId = :peerId LIMIT 1")
    suspend fun getPeer(peerId: String): DeviceMeshPeerEntity?

    @Query("UPDATE device_mesh_peers SET displayName = :displayName WHERE peerId = :peerId")
    suspend fun renamePeer(peerId: String, displayName: String)

    @Query("DELETE FROM device_mesh_peers WHERE peerId = :peerId")
    suspend fun deletePeer(peerId: String)

    @Query("UPDATE device_mesh_peers SET lastSeenUtc = :lastSeenUtc, lastSyncedCycleKey = :cycleKey, status = :status WHERE peerId = :peerId")
    suspend fun updatePeerSync(peerId: String, lastSeenUtc: Long, cycleKey: String?, status: String)

    @Insert
    suspend fun enqueueOutbox(item: MeshOutboxEntity): Long

    @Query("SELECT * FROM mesh_outbox WHERE sent = 0 ORDER BY createdAtUtc ASC LIMIT 100")
    suspend fun getPendingOutbox(): List<MeshOutboxEntity>

    @Query("UPDATE mesh_outbox SET sent = 1 WHERE id = :id")
    suspend fun markOutboxSent(id: Long)

    @Query("DELETE FROM mesh_outbox WHERE sent = 1 AND createdAtUtc < :cutoffUtc")
    suspend fun pruneSentOutbox(cutoffUtc: Long)
}
