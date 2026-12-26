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

    @Insert
    suspend fun enqueueOutbox(item: MeshOutboxEntity): Long

    @Query("SELECT * FROM mesh_outbox WHERE sent = 0 ORDER BY createdAtUtc ASC LIMIT 100")
    suspend fun getPendingOutbox(): List<MeshOutboxEntity>

    @Query("UPDATE mesh_outbox SET sent = 1 WHERE id = :id")
    suspend fun markOutboxSent(id: Long)
}
