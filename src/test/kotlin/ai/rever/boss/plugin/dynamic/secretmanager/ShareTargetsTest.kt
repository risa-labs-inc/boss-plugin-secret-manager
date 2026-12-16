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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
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

    // ---- live-test regressions (2026-12-15, isolated BOSS against a local Supabase) ----

    /** Live: with the database down the dialog kept the last results and said nothing. */
    @Test
    fun `a failed search says so in the dialog and clears the old results`() = runTest {
        val supabase = ScriptedSupabase(recipients = """{"success":true,"data":[{"user_id":"u2","email":"bob@example.com"}]}""")
        val vm = viewModel(this, supabase)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        vm.searchUsersForSharing("bob")
        advanceUntilIdle()
        assertEquals(listOf("u2"), vm.state.availableUsers.map { it.id })

        supabase.recipients = null
        supabase.directory = null
        vm.searchUsersForSharing("erin")
        advanceUntilIdle()

        assertEquals(emptyList(), vm.state.availableUsers, "bob must not stand in as the answer for erin")
        assertEquals("Couldn't search people right now. Check your connection and try again.", vm.state.shareDialogError)
        assertNull(vm.state.errorMessage, "not the panel error behind the modal")

        supabase.recipients = """{"success":true,"data":[{"user_id":"u3","email":"erin@example.com"}]}"""
        supabase.directory = "[]"
        vm.searchUsersForSharing("erin")
        advanceUntilIdle()
        assertEquals(listOf("u3"), vm.state.availableUsers.map { it.id })
        assertNull(vm.state.shareDialogError, "a good answer clears the error")
    }

    @Test
    fun `a slow answer for an older query never replaces the newer one`() = runTest {
        val supabase = ScriptedSupabase(
            recipients = """{"success":true,"data":[{"user_id":"u3","email":"erin@example.com"}]}""",
            latency = { if ("\"er\"" in it) 2_000L else 10L },
        )
        val vm = viewModel(this, supabase)
        advanceUntilIdle()

        vm.searchUsersForSharing("er")
        advanceTimeBy(50) // "er" is in flight (2 s) when "erin" is typed
        vm.searchUsersForSharing("erin")
        advanceUntilIdle()

        assertTrue(supabase.recipientParams.any { "\"er\"" in it }, "precondition: the older search was sent")
        assertFalse(vm.state.isLoadingUsers)
        assertEquals(listOf("u3"), vm.state.availableUsers.map { it.id })
    }

    @Test
    fun `a refused share shows the server's reason in the dialog`() = runTest {
        val shares = RecordingShares(
            refusal = "Unauthorized: you can share with the roles of your own organisations. Other roles need the secret.share.role permission.",
        )
        val vm = viewModel(this, ScriptedSupabase(), shares)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()

        vm.shareSecret(ShareSecretRequestData(secretId = "s1", targetUserId = "u2"))
        advanceUntilIdle()

        assertEquals(
            "You can share with the roles of your own organisations. Other roles need the secret.share.role permission.",
            vm.state.shareDialogError,
        )
        assertNull(vm.state.errorMessage)
        assertFalse(vm.state.isOperationInProgress)

        vm.hideShareDialog()
        assertNull(vm.state.shareDialogError, "closing the dialog drops its error")
    }

    @Test
    fun `transport noise and dead sessions read as people words`() {
        val fallback = "Couldn't share. Try again."
        assertEquals(fallback, ShareTargets.friendlyError("rpc(share_secret): Supabase request failed (HTTP 500)", fallback))
        assertEquals(fallback, ShareTargets.friendlyError(null, fallback))
        assertEquals(ShareTargets.SESSION_EXPIRED, ShareTargets.friendlyError("JWT expired", fallback))
        assertEquals(ShareTargets.SESSION_EXPIRED, ShareTargets.friendlyError("Not authenticated", fallback))
        assertEquals("Secret not found", ShareTargets.friendlyError("Secret not found", fallback))
    }

    @Test
    fun `a role share is labelled the way the Roles tab names it`() {
        val share = ai.rever.boss.plugin.api.SecretShareData(
            shareId = "sh1", sharedWithRoleId = "r1", sharedWithRoleName = "acme_engineering",
            accessLevel = "read", sharedByEmail = "me@example.com", createdAt = "2026-12-15T00:00:00Z",
        )
        val offered = listOf(ShareRoleRow("r1", "Engineering", null, "Acme Health"))
        assertEquals("Engineering · Acme Health", presentShareTarget(share, null, offered).label)
        assertEquals("acme_engineering", presentShareTarget(share, null).label, "falls back to the stored name")
    }

    // ---- review follow-ups (PR #40 bot review, 15 Dec) ----

    /** A revocation must close the gate: no Roles tab built from the old global list, and no share to it. */
    @Test
    fun `a revoked permission drops the global roles it loaded`() = runTest {
        val auth = MutableAuth(setOf(PERMISSION_SHARE_WITH_ROLE))
        val roles = RolesBackend(auth)
        val shares = RecordingShares()
        val vm = viewModelWith(this, roles, shares, auth)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        assertEquals(listOf("g1", "r1"), vm.state.availableRoles.map { it.id }, "precondition: every role")

        auth.set(emptySet())
        advanceUntilIdle()

        assertEquals(listOf("r1"), vm.state.availableRoles.map { it.id })
        assertFalse(vm.state.canShareWithRole("g1"))
        vm.shareSecret(ShareSecretRequestData(secretId = "s1", targetRoleId = "g1"))
        advanceUntilIdle()
        assertEquals(0, shares.shares.size, "the client gate refuses the previously offered global role")
    }

    /** A grant landing while the org-only fetch is in flight must not leave the narrower list seated. */
    @Test
    fun `a permission landing mid-fetch ends with the permission's list`() = runTest {
        val auth = MutableAuth(emptySet())
        val roles = RolesBackend(auth, latencyWithout = 1_000L)
        val vm = viewModelWith(this, roles, RecordingShares(), auth)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceTimeBy(100)
        auth.set(setOf(PERMISSION_SHARE_WITH_ROLE))
        advanceUntilIdle()

        assertEquals(listOf("g1", "r1"), vm.state.availableRoles.map { it.id })
        assertFalse(vm.state.isLoadingRoles)
    }

    /** For a plain user the view answers with only themselves; a failed RPC is then an error, not "no one". */
    @Test
    fun `a failed teammate RPC is an error even though the view answered`() = runTest {
        val supabase = ScriptedSupabase(recipients = null, directory = """[{"id":"me","email":"me@example.com"}]""")
        val vm = viewModel(this, supabase)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()

        assertEquals("Couldn't search people right now. Check your connection and try again.", vm.state.shareDialogError)
    }

    @Test
    fun `a success-false reply's reason is kept`() {
        assertEquals("Not authenticated", ShareTargets.failureReason("""{"success":false,"error":"Not authenticated"}"""))
        assertNull(ShareTargets.failureReason("""{"success":true,"data":[]}"""))
    }

    @Test
    fun `wildcards in a search are literal and only real transport noise is hidden`() {
        assertEquals("%50\\%\\_off%", ShareTargets.ilikeContains("50%_off"))
        val fallback = "Couldn't share. Try again."
        assertEquals("You can share with at most 500 people", ShareTargets.friendlyError("You can share with at most 500 people", fallback))
        assertTrue(ShareTargets.isMissingFunction("rpc(x): Supabase request failed (HTTP 404)"))
        assertFalse(ShareTargets.isMissingFunction("rpc(x): Supabase request failed (HTTP 500)"))
    }


    /** Roles are per user; neither account holds the permission, so nothing else would clear them. */
    @Test
    fun `a different account on the same panel does not see the last one's roles`() = runTest {
        val auth = MutableAuth(emptySet())
        val roles = RolesBackend(auth)
        val vm = viewModelWith(this, roles, RecordingShares(), auth)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        assertEquals(listOf("r1"), vm.state.availableRoles.map { it.id }, "precondition")
        vm.hideShareDialog()

        auth.signInAs("someone-else")
        advanceUntilIdle()
        assertTrue(vm.state.availableRoles.isEmpty(), "the previous account's roles are gone")
        assertFalse(vm.state.canShareWithRole("r1"))

        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        assertEquals(2, roles.rpcCalls, "the new account asks for its own")
    }

    @Test
    fun `an admin on a backend without the recipients RPC who matches nobody sees no one, not an outage`() = runTest {
        val supabase = ScriptedSupabase(recipients = null, directory = "[]")
        val vm = viewModelWith(this, supabase, RecordingShares(), MutableAuth(emptySet(), admin = true))
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()

        assertNull(vm.state.shareDialogError)
        assertTrue(vm.state.availableUsers.isEmpty())
    }

    @Test
    fun `a host that throws is a failed search, not a cancelled plugin`() = runTest {
        val throwing = object : SupabaseDataProvider by ScriptedSupabase() {
            override suspend fun select(table: String, columns: String, filters: List<QueryFilter>, range: QueryRange?): Result<String> =
                throw IllegalStateException("boom")
        }
        val vm = viewModel(this, throwing)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        // The recipients RPC answered with nobody and the directory threw: the answer is "nobody",
        // and above all the scope is still alive for the next search.
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        assertFalse(vm.state.isLoadingUsers)
    }

    @Test
    fun `database constraint text is never shown to people`() {
        val fallback = "Couldn't share. Try again."
        assertEquals(fallback, ShareTargets.friendlyError("""duplicate key value violates unique constraint "secret_shares_secret_id_user_id_key"""", fallback))
        assertEquals(fallback, ShareTargets.friendlyError("new row violates row-level security policy for table \"secret_shares\"", fallback))
        assertEquals(
            "You must be the owner, an organisation administrator, or an admin to share this secret",
            ShareTargets.friendlyError("Unauthorized: You must be the owner, an organisation administrator, or an admin to share this secret", fallback),
        )
    }

    @Test
    fun `a transient roles failure is asked again on the next open`() = runTest {
        val auth = MutableAuth(emptySet())
        val roles = RolesBackend(auth, failWith = "rpc(list_shareable_secret_roles): Supabase request failed (HTTP 500)")
        val vm = viewModelWith(this, roles, RecordingShares(), auth)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        vm.hideShareDialog()
        roles.failWith = null
        vm.showShareDialog(SECRET)
        advanceUntilIdle()

        assertEquals(2, roles.rpcCalls)
        assertEquals(listOf("r1"), vm.state.availableRoles.map { it.id })
    }

    @Test
    fun `reopening discovers roles after joining an organisation`() = runTest {
        val backend = ScriptedSupabase(roles = """{"success":true,"data":[]}""")
        val vm = viewModel(this, backend)
        advanceUntilIdle()
        assertEquals(0, backend.roleRpcCalls, "role discovery stays lazy")
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        assertFalse(vm.state.showRolesTab)
        vm.hideShareDialog()

        backend.roles = """{"success":true,"data":[{"id":"new-role","name":"Member"}]}"""
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        assertEquals(2, backend.roleRpcCalls)
        assertEquals(listOf("new-role"), vm.state.availableRoles.map { it.id })
        assertTrue(vm.state.showRolesTab)
        vm.dispose()
    }

    @Test
    fun `reopening clears roles after leaving an organisation`() = runTest {
        val backend = ScriptedSupabase(roles = """{"success":true,"data":[{"id":"old-role","name":"Member"}]}""", rolesLatency = 100)
        val vm = viewModel(this, backend)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        assertTrue(vm.state.canShareWithRole("old-role"))
        vm.hideShareDialog()

        backend.roles = """{"success":true,"data":[]}"""
        vm.showShareDialog(SECRET)
        assertTrue(vm.state.isLoadingRoles)
        assertTrue(vm.state.availableRoles.isEmpty(), "old roles cannot be acted on during refresh")
        assertFalse(vm.state.canShareWithRole("old-role"))
        advanceUntilIdle()
        assertEquals(2, backend.roleRpcCalls)
        assertFalse(vm.state.showRolesTab)
        assertTrue(vm.state.availableRoles.isEmpty())
        vm.dispose()
    }

    @Test
    fun `a role response from a closed dialog cannot replace the reopened result`() = runTest {
        val releaseOld = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        val backend = object : SupabaseDataProvider by ScriptedSupabase() {
            override suspend fun rpc(function: String, parameters: String): Result<String> {
                if (function != ShareTargets.ROLES_RPC) return Result.success("""{"success":true,"data":[]}""")
                if (++calls == 1) {
                    releaseOld.await()
                    return Result.success("""{"success":true,"data":[{"id":"old-role","name":"Member"}]}""")
                }
                return Result.success("""{"success":true,"data":[]}""")
            }
        }
        val vm = viewModel(this, backend)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        runCurrent()
        assertEquals(1, calls)
        vm.hideShareDialog()
        vm.showShareDialog(SECRET)
        runCurrent()
        assertEquals(2, calls, "reopening supersedes the earlier request")
        assertFalse(vm.state.isLoadingRoles)
        releaseOld.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.state.availableRoles.isEmpty())
        assertFalse(vm.state.canShareWithRole("old-role"))
        vm.dispose()
    }

    @Test
    fun `an ordinary member caches only a missing roles RPC across openings`() = runTest {
        val backend = ScriptedSupabase(roles = null)
        val vm = viewModel(this, backend)
        advanceUntilIdle()
        repeat(2) {
            vm.showShareDialog(SECRET)
            advanceUntilIdle()
            assertNull(vm.state.shareRolesError)
            assertFalse(vm.state.showRolesTab)
            vm.hideShareDialog()
        }
        assertEquals(1, backend.roleRpcCalls)
        assertEquals(0, backend.roleSelects, "missing RPC does not grant access to the global role table")
        vm.dispose()
    }

    @Test
    fun `member role errors survive successful people lookup in either completion order and recover`() = runTest {
        for (rolesFirst in listOf(true, false)) {
            for (failure in listOf("HTTP 500", "HTTP 401", "envelope", "malformed", "throws")) {
                var recovered = false
                val backend = object : SupabaseDataProvider by ScriptedSupabase() {
                    override suspend fun rpc(function: String, parameters: String): Result<String> {
                        if (function == ShareTargets.ROLES_RPC) {
                            kotlinx.coroutines.delay(if (rolesFirst) 10 else 100)
                            if (recovered) return Result.success("""{"success":true,"data":[{"id":"r1","name":"Member"}]}""")
                            return when (failure) {
                                "envelope" -> Result.success("""{"success":false,"error":"Not authenticated"}""")
                                "malformed" -> Result.success("not json")
                                "throws" -> throw IllegalStateException("HTTP 500")
                                else -> Result.failure(IllegalStateException(failure))
                            }
                        }
                        kotlinx.coroutines.delay(if (rolesFirst) 100 else 10)
                        return Result.success("""{"success":true,"data":[{"user_id":"u2","email":"mate@example.com"}]}""")
                    }
                }
                val vm = viewModel(this, backend)
                advanceUntilIdle()
                vm.showShareDialog(SECRET)
                advanceUntilIdle()
                assertTrue(vm.state.shareRolesError != null, "$failure / rolesFirst=$rolesFirst")
                assertEquals(vm.state.shareRolesError, vm.state.shareErrors)
                assertTrue(vm.state.availableRoles.isEmpty())
                assertEquals(listOf("u2"), vm.state.availableUsers.map { it.id })
                vm.searchUsersForSharing("mate")
                advanceUntilIdle()
                assertTrue(vm.state.shareErrors != null, "people success cannot clear roles error")
                recovered = true
                vm.loadAvailableRoles()
                advanceUntilIdle()
                assertNull(vm.state.shareErrors)
                assertTrue(vm.state.showRolesTab)
                assertEquals(listOf("r1"), vm.state.availableRoles.map { it.id })
                vm.dispose()
            }
        }
    }

    @Test
    fun `role recovery cannot clear a people failure`() = runTest {
        val backend = ScriptedSupabase(recipients = null, directory = null,
            roles = """{"success":true,"data":[{"id":"r1","name":"Member"}]}""")
        val vm = viewModel(this, backend)
        advanceUntilIdle()
        vm.showShareDialog(SECRET)
        advanceUntilIdle()
        val peopleError = vm.state.shareDialogError
        assertTrue(peopleError != null)
        vm.loadAvailableRoles()
        advanceUntilIdle()
        assertEquals(peopleError, vm.state.shareErrors)
    }

    private fun viewModelWith(test: TestScope, supabase: SupabaseDataProvider, secrets: SecretDataProvider, auth: AuthDataProvider) =
        SecretManagerViewModel(
            secretDataProvider = secrets,
            supabaseDataProvider = supabase,
            pluginStoreApiKeyProvider = null,
            scope = TestScope(StandardTestDispatcher(test.testScheduler)),
            authDataProvider = auth,
        ).also { it.initialize() }

    /** The roles RPC as BossConsole 20261215120000 answers it: every role with the permission, else the caller's org roles. */
    private class RolesBackend(
        private val auth: AuthDataProvider,
        private val latencyWithout: Long = 0L,
        var failWith: String? = null,
    ) : SupabaseDataProvider {
        var rpcCalls = 0
        override suspend fun select(table: String, columns: String, filters: List<QueryFilter>, range: QueryRange?): Result<String> =
            Result.success("[]")

        override suspend fun rpc(function: String, parameters: String): Result<String> {
            if (function != ShareTargets.ROLES_RPC) return Result.success("""{"success":true,"data":[]}""")
            rpcCalls++
            failWith?.let { return Result.failure(IllegalStateException(it)) }
            val all = auth.hasPermission(PERMISSION_SHARE_WITH_ROLE)
            if (!all) kotlinx.coroutines.delay(latencyWithout)
            return Result.success(
                if (all) """{"success":true,"all_roles":true,"data":[{"id":"g1","name":"user"},{"id":"r1","name":"Member","org_name":"Risa"}]}"""
                else """{"success":true,"all_roles":false,"data":[{"id":"r1","name":"Member","org_name":"Risa"}]}""",
            )
        }
    }

    private class MutableAuth(perms: Set<String>, admin: Boolean = false) : AuthDataProvider {
        private val userFlow = MutableStateFlow<UserData?>(UserData("me", "me@example.com", null, null, listOf("user"), 0L))
        override val currentUser: StateFlow<UserData?> = userFlow
        fun signInAs(id: String) { userFlow.value = UserData(id, "$id@example.com", null, null, listOf("user"), 0L) }
        override val isAdmin: StateFlow<Boolean> = MutableStateFlow(admin)
        private val permsFlow = MutableStateFlow(perms)
        override val userPermissions: StateFlow<Set<String>> = permsFlow
        fun set(p: Set<String>) { permsFlow.value = p }
        override fun hasPermission(permission: String): Boolean = permission in permsFlow.value
        override fun hasAnyPermission(vararg permissions: String): Boolean = permissions.any { hasPermission(it) }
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
        var recipients: String? = """{"success":true,"data":[]}""",
        var directory: String? = "[]",
        var roles: String? = null,
        private val rolesLatency: Long = 0L,
        /** Virtual milliseconds the recipients RPC takes for a given params body. */
        private val latency: (String) -> Long = { 0L },
    ) : SupabaseDataProvider {
        val recipientParams = mutableListOf<String>()
        var roleSelects = 0
            private set
        var roleRpcCalls = 0
            private set

        override suspend fun select(table: String, columns: String, filters: List<QueryFilter>, range: QueryRange?): Result<String> =
            when (table) {
                "users_with_roles" -> directory?.let { Result.success(it) }
                    ?: Result.failure(IllegalStateException("select(users_with_roles): Supabase request failed (HTTP 503)"))
                "roles" -> { roleSelects++; Result.success("[]") }
                else -> Result.success("[]")
            }

        override suspend fun rpc(function: String, parameters: String): Result<String> {
            val body = when (function) {
                ShareTargets.RECIPIENTS_RPC -> {
                    recipientParams += parameters
                    kotlinx.coroutines.delay(latency(parameters))
                    recipients
                }
                ShareTargets.ROLES_RPC -> {
                    roleRpcCalls++
                    kotlinx.coroutines.delay(rolesLatency)
                    roles
                }
                else -> null
            }
            return body?.let { Result.success(it) } ?: Result.failure(IllegalStateException("rpc($function): Supabase request failed (HTTP 404)"))
        }
    }

    private class RecordingShares(private val refusal: String? = null) : SecretDataProvider by FakeSecretDataProvider(listOf(SECRET)) {
        val shares = mutableListOf<ShareSecretRequestData>()
        override suspend fun shareSecret(request: ShareSecretRequestData): Result<Unit> {
            if (refusal != null) return Result.failure(IllegalStateException(refusal))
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
