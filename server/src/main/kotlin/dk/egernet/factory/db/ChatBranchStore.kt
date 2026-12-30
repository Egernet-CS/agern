package dk.egernet.factory.db

import java.util.UUID

/** Which user's chats a branch on GitHub belongs to (docs/ARCHITECTURE.md §7 "Branches of a chat"). Blocking. */
class ChatBranchStore(private val db: Db) {
    fun owner(repo: String, branch: String): UUID? =
        db.queryOne("SELECT owner_id FROM chat_branches WHERE lower(repo) = lower(?) AND branch = ?", repo, branch) { it.uuid("owner_id") }

    /** Makes the branch [ownerId]'s when nobody has it; whether it is theirs now. */
    fun claim(repo: String, branch: String, ownerId: UUID, sessionId: UUID?): Boolean {
        db.update(
            "INSERT INTO chat_branches(repo, branch, owner_id, session_id) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING", repo, branch, ownerId, sessionId,
        )
        return owner(repo, branch) == ownerId
    }

    fun release(repo: String, branch: String, ownerId: UUID) =
        db.update("DELETE FROM chat_branches WHERE lower(repo) = lower(?) AND branch = ? AND owner_id = ?", repo, branch, ownerId)
}
