package app.raum.agent

import app.raum.data.database.AgentProposalDao
import app.raum.data.database.AgentProposalEntity
import java.time.Instant
import java.util.UUID

class RoomProposalStore(private val dao: AgentProposalDao) : ProposalStore {
    override suspend fun all(): List<Proposal> = dao.all().mapNotNull { it.toProposal() }
    override suspend fun put(p: Proposal) = dao.put(p.toEntity())
    override suspend fun delete(id: UUID) = dao.delete(id.toString())
    override suspend fun deleteForClient(clientId: String) = dao.deleteForClient(clientId)
    override suspend fun clear() = dao.clear()

    private fun Proposal.toEntity() = AgentProposalEntity(
        id = id.toString(), clientId = clientId, clientName = clientName, kind = kind.name, targetId = targetId.toString(),
        isUpdate = isUpdate,
        payload = scene?.let(ProposalCodec::encodeScene) ?: automation?.let(ProposalCodec::encodeAutomation) ?: "",
        baseHash = baseHash, createdAtMs = createdAt.toEpochMilli(),
    )

    /** Unlesbare Einträge (z. B. nach einer Formatänderung) fallen weg, statt die Liste zu blockieren. */
    private fun AgentProposalEntity.toProposal(): Proposal? = runCatching {
        val k = ProposalKind.valueOf(kind)
        Proposal(
            id = UUID.fromString(id), clientId = clientId, clientName = clientName, kind = k,
            targetId = UUID.fromString(targetId), isUpdate = isUpdate,
            scene = if (k == ProposalKind.SCENE_UPSERT) ProposalCodec.decodeScene(payload) ?: return null else null,
            automation = if (k == ProposalKind.AUTOMATION_UPSERT) ProposalCodec.decodeAutomation(payload) ?: return null else null,
            baseHash = baseHash, createdAt = Instant.ofEpochMilli(createdAtMs),
        )
    }.getOrNull()
}
