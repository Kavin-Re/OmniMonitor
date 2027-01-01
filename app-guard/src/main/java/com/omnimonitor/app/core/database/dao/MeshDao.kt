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

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOutbox(item: MeshOutboxEntity)

    /** Commands first, in the order they were given, then requests, then the rest. */
    @Query(
        "SELECT * FROM mesh_outbox WHERE status = 'QUEUED' AND kind != 'ACK' AND expiresAtUtc > :nowUtc " +
            "ORDER BY CASE kind WHEN 'COMMAND' THEN 0 WHEN 'REQUEST' THEN 1 ELSE 2 END, createdAtUtc, rowid LIMIT 100"
    )
    suspend fun getPendingOutbox(nowUtc: Long): List<MeshOutboxEntity>

    @Query("SELECT * FROM mesh_outbox WHERE relayed = 0 AND status = 'QUEUED' AND expiresAtUtc > :nowUtc ORDER BY createdAtUtc, rowid LIMIT 50")
    suspend fun getNotRelayed(nowUtc: Long): List<MeshOutboxEntity>

    @Query("UPDATE mesh_outbox SET relayed = 1 WHERE tokenId = :tokenId")
    suspend fun markRelayed(tokenId: String)

    @Query("SELECT * FROM mesh_outbox WHERE kind = :kind ORDER BY createdAtUtc, rowid LIMIT 100")
    suspend fun getKind(kind: String): List<MeshOutboxEntity>

    @Query("DELETE FROM mesh_outbox WHERE kind = :kind")
    suspend fun deleteKind(kind: String)

    /** Returns how many rows there were for this receiver. */
    @Query("UPDATE mesh_outbox SET status = :status WHERE tokenId = :tokenId AND targetPeerId = :targetPeerId")
    suspend fun setStatus(tokenId: String, targetPeerId: String, status: String): Int

    @Query("UPDATE mesh_outbox SET status = :status WHERE tokenId = :tokenId AND targetPeerId = :targetPeerId AND status = 'QUEUED'")
    suspend fun setStatusIfOpen(tokenId: String, targetPeerId: String, status: String)

    @Query("SELECT * FROM mesh_outbox WHERE kind = 'COMMAND' ORDER BY createdAtUtc DESC, rowid DESC LIMIT :limit")
    fun observeRecentCommands(limit: Int): Flow<List<MeshOutboxEntity>>

    @Query("DELETE FROM mesh_outbox WHERE expiresAtUtc < :cutoffUtc")
    suspend fun pruneOutbox(cutoffUtc: Long)
}
