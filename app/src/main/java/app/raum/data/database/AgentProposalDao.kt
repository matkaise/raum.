package app.raum.data.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface AgentProposalDao {
    @Query("SELECT * FROM agent_proposals ORDER BY createdAtMs, id")
    suspend fun all(): List<AgentProposalEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: AgentProposalEntity)

    @Query("DELETE FROM agent_proposals WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM agent_proposals WHERE clientId = :clientId")
    suspend fun deleteForClient(clientId: String)

    @Query("DELETE FROM agent_proposals")
    suspend fun clear()
}
