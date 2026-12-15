package ai.rever.boss.plugin.dynamic.secretmanager

import ai.rever.boss.plugin.api.AuthDataProvider
import ai.rever.boss.plugin.api.QueryFilter
import ai.rever.boss.plugin.api.QueryRange
import ai.rever.boss.plugin.api.SecretDataProvider
import ai.rever.boss.plugin.api.SecretEntryData
import ai.rever.boss.plugin.api.ShareSecretRequestData
import ai.rever.boss.plugin.api.SupabaseDataProvider
import ai.rever.boss.plugin.api.UserData
import ai.rever.boss.plugin.dynamic.secretmanager.ai.FakeSecretDataProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The share dialog's targets for a plain (non-admin) user: the "No users found" bug and
 * the missing Roles tab, both reported 2026-12-15.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShareTargetsTest {

    // ---- parsing ----------------------------------------------------------------

    @Test
    fun `recipients parse from the RPC envelope`() {
        val rows = ShareTargets.parseRecipients(
            """{"success":true,"data":[{"user_id":"u2","email":"mate@example.com","display_name":"Mate","org_name":"Team"}]}""",
        )
        assertEquals(listOf(ShareUserRow("u2", "mate@example.com")), rows)
    }

    @Test
    fun `a failed or unreadable RPC reply is null, not an empty list`() {
        assertNull(ShareTargets.parseRecipients("""{"success":false,"error":"Not authenticated"}"""))
        assertNull(ShareTargets.parseRecipients("[]"))
        assertNull(ShareTargets.parseShareableRoles("not json"))
    }

    @Test
    fun `shareable roles carry their organisation`() {
        val roles = ShareTargets.parseShareableRoles(
            """{"success":true,"all_roles":false,"data":[{"id":"r1","name":"Member","description":null,"org_id":"o1","org_name":"Risa","kind":"user"}]}""",
        )
        assertEquals(listOf(ShareRoleRow("r1", "Member", null, "Risa")), roles)
    }

    @Test
    fun `recipient params trim and omit a blank query`() {
        assertEquals("""{"p_limit":10}""", ShareTargets.recipientsParams("  "))
        assertEquals("""{"p_query":"mate","p_limit":10}""", ShareTargets.recipientsParams(" mate "))
    }

    @Test
    fun `merge puts teammates first, dedupes and drops the caller`() {
        val merged = ShareTargets.mergeUsers(
            recipients = listOf(ShareUserRow("u2", "mate@example.com")),
            directory = listOf(ShareUserRow("me", "me@example.com"), ShareUserRow("u2", "mate@example.com"), ShareUserRow("u3", "x@example.com")),
            selfId = "me",
        )
        assertEquals(listOf("u2", "u3"), merged?.map { it.id })
    }

    @Test
    fun `merge is null only when both sources failed`() {
        assertNull(ShareTargets.mergeUsers(null, null, "me"))
        assertEquals(emptyList(), ShareTargets.mergeUsers(emptyList(), null, "me"))
    }

    // ---- the ViewModel, as a plain user -----------------------------------------

    /** The reported bug: the view gives a plain user only themselves; teammates must still show. */
    @Test
    fun `a plain user finds a teammate`() = runTest {
        val supabase = ScriptedSupabase(
            recipients = """{"success":true,"data":[{"user_id":"u2","email":"mate@example.com"}]}""",
            directory = """[{"id":"me","email":"me@example.com"}]""",
        )
        val vm = viewModel(this, supabase)
        advanceUntilIdle()

        vm.searchUsersForSharing("mate")
        advanceUntilIdle()

        assertEquals(listOf(ShareUserRow("u2", "mate@example.com")), vm.state.availableUsers)
        assertEquals("""{"p_query":"mate","p_limit":10}""", supabase.recipientParams.last())
    }

    @Test
    fun `an older backend without the RPC still lists what the view returns`() = runTest {
        val supabase = ScriptedSupabase(recipients = null, directory = """[{"id":"u9","email":"admin-visible@example.com"}]""")
        val vm = viewModel(this, supabase)
        advanceUntilIdle()

        vm.loadAvailableUsers()
        advanceUntilIdle()

        assertEquals(listOf("u9"), vm.state.availableUsers.map { it.id })
        assertNull(vm.state.errorMessage)
    }

    /** The second half of the report: a plain member gets a Roles tab with their org's roles. */
    @Test
    fun `a plain member sees their organisation roles and can share with one`() = runTest {
        val supabase = ScriptedSupabase(
            roles = """{"success":true,"all_roles":false,"data":[{"id":"r1","name":"Member","org_name":"Risa"}]}""",
        )
        val shares = RecordingShares()
        val vm = viewModel(this, supabase, shares)
        advanceUntilIdle()

        vm.showShareDialog(SECRET)
        advanceUntilIdle()

        assertFalse(vm.state.canShareWithRoles, "precondition: no global permission")
        assertTrue(vm.state.showRolesTab)
        assertEquals(listOf(ShareRoleRow("r1", "Member", null, "Risa")), vm.state.availableRoles)

        vm.shareSecret(ShareSecretRequestData(secretId = "s1", targetRoleId = "r1"))
        advanceUntilIdle()
        assertEquals(listOf("r1"), shares.shares.map { it.targetRoleId })
    }

    @Test
    fun `a role the server did not offer is still refused`() = runTest {
        val supabase = ScriptedSupabase(
            roles = """{"success":true,"all_roles":false,"data":[{"id":"r1","name":"Member","org_name":"Risa"}]}""",
        )
        val shares = RecordingShares()
        val vm = viewModel(this, supabase, shares)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()

        vm.shareSecret(ShareSecretRequestData(secretId = "s1", targetRoleId = "global-user"))
        advanceUntilIdle()

        assertEquals(0, shares.shares.size)
    }

    @Test
    fun `no offered roles and no permission keeps the tab hidden`() = runTest {
        val supabase = ScriptedSupabase(roles = """{"success":true,"all_roles":false,"data":[]}""")
        val vm = viewModel(this, supabase)
        advanceUntilIdle()

        vm.showShareDialog(SECRET)
        advanceUntilIdle()

        assertFalse(vm.state.showRolesTab)
        assertEquals(0, supabase.roleSelects, "the full role table is never read without the permission")
    }

    // ---------------------------------------------------------------------------------

    private fun viewModel(
        test: TestScope,
        supabase: SupabaseDataProvider,
        secrets: SecretDataProvider = FakeSecretDataProvider(listOf(SECRET)),
    ): SecretManagerViewModel =
        SecretManagerViewModel(
            secretDataProvider = secrets,
            supabaseDataProvider = supabase,
            pluginStoreApiKeyProvider = null,
            scope = TestScope(StandardTestDispatcher(test.testScheduler)),
            authDataProvider = PlainUser,
        ).also { it.initialize() }

    /** Null for an RPC means "this backend does not have it" (PostgREST 404). */
    private class ScriptedSupabase(
        private val recipients: String? = """{"success":true,"data":[]}""",
        private val directory: String = "[]",
        private val roles: String? = null,
    ) : SupabaseDataProvider {
        val recipientParams = mutableListOf<String>()
        var roleSelects = 0
            private set

        override suspend fun select(table: String, columns: String, filters: List<QueryFilter>, range: QueryRange?): Result<String> =
            when (table) {
                "users_with_roles" -> Result.success(directory)
                "roles" -> { roleSelects++; Result.success("[]") }
                else -> Result.success("[]")
            }

        override suspend fun rpc(function: String, parameters: String): Result<String> {
            val body = when (function) {
                ShareTargets.RECIPIENTS_RPC -> { recipientParams += parameters; recipients }
                ShareTargets.ROLES_RPC -> roles
                else -> null
            }
            return body?.let { Result.success(it) } ?: Result.failure(IllegalStateException("404 function not found"))
        }
    }

    private class RecordingShares : SecretDataProvider by FakeSecretDataProvider(listOf(SECRET)) {
        val shares = mutableListOf<ShareSecretRequestData>()
        override suspend fun shareSecret(request: ShareSecretRequestData): Result<Unit> {
            shares += request
            return Result.success(Unit)
        }
    }

    private object PlainUser : AuthDataProvider {
        override val currentUser: StateFlow<UserData?> =
            MutableStateFlow(UserData("me", "me@example.com", null, null, listOf("user"), 0L))
        override val isAdmin: StateFlow<Boolean> = MutableStateFlow(false)
        override val userPermissions: StateFlow<Set<String>> = MutableStateFlow(setOf("secret.read"))
        override fun hasPermission(permission: String): Boolean = permission in userPermissions.value
        override fun hasAnyPermission(vararg permissions: String): Boolean = permissions.any { hasPermission(it) }
    }

    private companion object {
        val SECRET = SecretEntryData(
            id = "s1",
            website = "github.com",
            username = "someone",
            password = "hunter2",
            createdAt = "2026-12-15T00:00:00Z",
            updatedAt = "2026-12-15T00:00:00Z",
        )
    }
}
