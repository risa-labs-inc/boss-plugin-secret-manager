package ai.rever.boss.plugin.dynamic.secretmanager

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Who the share dialog can offer.
 *
 * USERS. `users_with_roles` was the only source, and its RLS lets a plain user read only
 * their own row, so for everyone but a deployment admin every search said "No users
 * found". `list_shareable_recipients` is the server's reviewed picker: the caller's
 * teammates in vetted organisations. The view is still read and merged, because an
 * admin can see every account through it.
 *
 * ROLES. `list_shareable_secret_roles` (BossConsole 20261215120000) returns the roles of
 * the caller's own organisations, and every role for a `secret.share.role` holder. On a
 * backend without it, only a permission holder gets the old full `roles` list.
 */
internal object ShareTargets {
    const val RECIPIENTS_RPC = "list_shareable_recipients"
    const val ROLES_RPC = "list_shareable_secret_roles"
    const val PAGE = 10

    private val json = Json { ignoreUnknownKeys = true }

    fun recipientsParams(query: String?, limit: Int = PAGE): String =
        buildJsonObject {
            val q = query?.trim().orEmpty()
            if (q.isNotEmpty()) put("p_query", q)
            put("p_limit", limit)
        }.toString()

    /** `{success, data: [{user_id, email, ...}]}`; null when the reply is a failure or unreadable. */
    fun parseRecipients(body: String): List<ShareUserRow>? {
        val rows = successData(body) ?: return null
        return rows.mapNotNull { row ->
            val o = row as? JsonObject ?: return@mapNotNull null
            val id = o.str("user_id") ?: o.str("id") ?: return@mapNotNull null
            val email = o.str("email") ?: return@mapNotNull null
            ShareUserRow(id, email)
        }
    }

    /** The `users_with_roles` select: a plain `[{id, email}]` array. */
    fun parseDirectory(body: String): List<ShareUserRow>? =
        runCatching { json.decodeFromString<List<ShareUserRow>>(body) }.getOrNull()

    /** `{success, all_roles, data: [{id, name, description, org_name}]}`; null when absent or failed. */
    fun parseShareableRoles(body: String): List<ShareRoleRow>? {
        val rows = successData(body) ?: return null
        return rows.mapNotNull { row ->
            val o = row as? JsonObject ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            val name = o.str("name") ?: return@mapNotNull null
            ShareRoleRow(id, name, o.str("description"), o.str("org_name"))
        }
    }

    /**
     * Teammates first, then anyone else the directory returned; one row per id, never the
     * caller (sharing with yourself does nothing), at most [limit]. Null only when both
     * sources failed, so the dialog can tell "nobody matches" from "could not ask".
     */
    fun mergeUsers(
        recipients: List<ShareUserRow>?,
        directory: List<ShareUserRow>?,
        selfId: String?,
        limit: Int = PAGE,
    ): List<ShareUserRow>? {
        // For a plain user the view always answers, with only their own row: a failed teammate
        // RPC plus that is "couldn't ask", not "no one" (the original bug's symptom, reworded).
        if (recipients == null && directory.orEmpty().none { it.id != selfId }) return null
        val seen = HashSet<String>()
        return (recipients.orEmpty() + directory.orEmpty())
            .filter { it.id != selfId && seen.add(it.id) }
            .take(limit)
    }

    /**
     * What the share dialog says when something fails. The server's own refusals are written for
     * people ("Unauthorized: you can share with the roles of your own organisations...") and are
     * shown as they are, minus the "Unauthorized:" prefix; transport noise ("rpc(...): Supabase
     * request failed (HTTP 500)") becomes [fallback]; a dead session says to sign in again.
     */
    fun friendlyError(raw: String?, fallback: String): String {
        val m = raw?.trim().orEmpty()
        val lower = m.lowercase()
        return when {
            m.isEmpty() -> fallback
            "not authenticated" in lower || "jwt expired" in lower || "http 401" in lower || ("session" in lower && "expired" in lower) ->
                SESSION_EXPIRED
            TECHNICAL.containsMatchIn(m) -> fallback
            else -> m.removePrefix("Unauthorized:").trim().replaceFirstChar { it.uppercase() }
        }
    }

    const val SESSION_EXPIRED = "Your BOSS session has expired. Sign in again, then retry."

    private val TECHNICAL = Regex(
        """rpc\(|select\(|violates|constraint|duplicate key|row-level security|relation "|column "|HTTP \d{3}|PGRST\d+|Supabase request|Exception|Request timeout|timed out|Unable to resolve|Connection refused|ECONN|socket""",
        RegexOption.IGNORE_CASE,
    )

    /** A `{success:false, error}` reply's reason, so the dialog can say it. */
    fun failureReason(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        if ((root["success"] as? JsonPrimitive)?.booleanOrNull != false) return null
        return root.str("error") ?: root.str("message")
    }

    /** PostgREST's "no such function" (an older backend), as opposed to a transient failure. */
    fun isMissingFunction(message: String?): Boolean {
        val m = message?.lowercase() ?: return false
        return "http 404" in m || "pgrst202" in m || "could not find the function" in m
    }

    /** `%q%` for ILIKE with the user's own `%`, `_` and `\` taken literally. */
    fun ilikeContains(q: String): String =
        "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    private fun successData(body: String): JsonArray? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        if ((root["success"] as? JsonPrimitive)?.booleanOrNull == false) return null
        return root["data"] as? JsonArray
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
}
