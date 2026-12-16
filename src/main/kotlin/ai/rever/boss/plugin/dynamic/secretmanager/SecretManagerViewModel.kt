package ai.rever.boss.plugin.dynamic.secretmanager

import ai.rever.boss.plugin.api.*
import ai.rever.boss.plugin.dynamic.secretmanager.ai.CredentialSource
import ai.rever.boss.plugin.dynamic.secretmanager.ai.ProviderCredentialStore
import ai.rever.boss.plugin.dynamic.secretmanager.ai.ProviderRegistry
import ai.rever.boss.plugin.dynamic.secretmanager.ai.SharedProviderDefinition
import ai.rever.boss.plugin.dynamic.secretmanager.ai.bossAiDefinitionRequest
import ai.rever.boss.plugin.dynamic.secretmanager.ai.managedProviderUpdate
import ai.rever.boss.plugin.dynamic.secretmanager.security.TotpCode
import ai.rever.boss.plugin.logging.BossLogger
import ai.rever.boss.plugin.logging.LogCategory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import ai.rever.boss.plugin.dynamic.secretmanager.security.PersonalVaultOwnershipException
import ai.rever.boss.plugin.dynamic.secretmanager.security.VaultHealth
import ai.rever.boss.plugin.dynamic.secretmanager.security.VaultHealthScanner
import ai.rever.boss.plugin.dynamic.secretmanager.security.VaultHealthScanException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ai.rever.boss.plugin.dynamic.secretmanager.security.VaultBackupService
import ai.rever.boss.plugin.dynamic.secretmanager.security.VaultBackupFiles
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }

// Long enough to paste into an external tool, short enough that a copied
// secret doesn't linger on the system clipboard indefinitely
private const val CLIPBOARD_CLEAR_DELAY_MS = 45_000L

// Server-side counterpart: share_secret refuses a role target without this
// (migration 20260809000000). Held by admin and boss_admin, not by `user`.
internal const val PERMISSION_SHARE_WITH_ROLE = "secret.share.role"

@Serializable
data class ShareUserRow(val id: String, val email: String)

/**
 * A host that throws instead of returning a failed Result would cancel the plugin scope
 * through `async`; turn it into the failure it is. Cancellation still propagates.
 */
private suspend fun <T> settled(call: suspend () -> Result<T>): Result<T> =
    try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

@Serializable
data class ShareRoleRow(
    val id: String,
    val name: String,
    val description: String? = null,
    /** The organisation an organisation role belongs to; null for a global role. */
    val orgName: String? = null,
) {
    /** The words both the Roles tab and a share row use: "Engineering · Acme Health". */
    val displayName: String get() = orgName?.let { "$name · $it" } ?: name
}

/**
 * ViewModel for Secret Manager panel.
 *
 * Uses SecretDataProvider, SupabaseDataProvider, and PluginStoreApiKeyProvider
 * interfaces for data operations. Matches the bundled plugin's state management pattern.
 */
class SecretManagerViewModel(
    private val secretDataProvider: SecretDataProvider?,
    private val supabaseDataProvider: SupabaseDataProvider?,
    private val pluginStoreApiKeyProvider: PluginStoreApiKeyProvider?,
    private val scope: CoroutineScope,
    /** Writes AI provider keys through the same store the AI Providers panel uses. */
    private val aiProviderStore: ProviderCredentialStore? = null,
    /** Opens a provider's key console, same affordance as the AI Providers panel. */
    private val splitViewOperations: SplitViewOperations? = null,
    /** Read-only: decides whether the share dialog offers role targets at all. */
    private val authDataProvider: AuthDataProvider? = null,
    /** Wall clock for regenerating a TOTP code at the instant of a copy. */
    private val unixTimeSeconds: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    private val logger = BossLogger.forComponent("SecretManager")

    // Job tracking to prevent race conditions
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var backupJob: Job? = null
    private var backupGeneration = 0L
    private var healthJob: Job? = null
    private var healthGeneration = 0L
    private var prepareDefinitionJob: Job? = null
    private var prepareDefinitionGeneration = 0L
    // Provider cancellation is best-effort: a transport may catch CancellationException and
    // still return. Generations ensure only the newest authorization snapshot may mutate state.
    private var secretsRequestGeneration = 0L
    private var shareRequestGeneration = 0L
    private var usersRequestGeneration = 0L
    private var rolesRequestGeneration = 0L
    private var usersSearchJob: Job? = null

    /**
     * The permission collector, which is the only launch here that never completes.
     *
     * `scope` is the *plugin* scope while this ViewModel is per panel instance, so an
     * uncancelled `collect` on a StateFlow roots this object for as long as the plugin is
     * loaded. What that retains is the problem: `state.secrets` holds `SecretEntryData`
     * with the decrypted `password` in it, so every panel open would strand a full
     * plaintext credential list. Every other launch in this class terminates, which is
     * why nothing needed a destroy hook before.
     */
    private var permissionJob: Job? = null

    /**
     * Set by [dispose]; guards the paths that would refill [SecretManagerState.secrets]
     * afterwards.
     *
     * Cancelling jobs is not enough on its own. A provider may catch cancellation and return a
     * Result, and `createSecret` / `updateSecret` can start a replacement load. The disposed flag
     * and request generations are therefore checked before every state write that carries
     * decrypted secrets, independent of transport cancellation behaviour.
     *
     * `deleteSecret` needs no guard: it filters the existing list, which [dispose] has already
     * emptied, so it cannot repopulate.
     *
     * Deliberately a flag rather than a child scope this class could cancel wholesale:
     * [copySecret]'s clipboard wipe is *meant* to outlive the panel by
     * [CLIPBOARD_CLEAR_DELAY_MS], and cancelling it would leave a copied credential on the
     * system clipboard indefinitely - trading a bounded in-memory reference for an unbounded
     * OS-level one.
     */
    private var disposed = false

    // Lazy-load guards for share-dialog data and the API-key permission check
    private var usersLoaded = false
    // Only an ordinary member's missing-RPC compatibility result survives dialog reopen.
    // Successful role lists depend on organisation membership, which can change mid-session.
    private var rolesRpcMissing = false
    // The account the cached share-dialog lists belong to (see observeRoleSharePermission)
    private var observedUserId: String? = null
    // True while availableUsers holds a search-filtered subset rather than the full list
    private var usersListFiltered = false
    private var apiKeyPermissionChecked = false

    // State
    var state by mutableStateOf(SecretManagerState())
        private set

    /** Kind filter in the Secrets section; here so it survives switching sections. */
    internal var vaultKind by mutableStateOf(VaultKind.LOGIN)

    /** False until the user picks a kind or creates a row; until then the panel opens on a non-empty kind. */
    internal var vaultKindChosen by mutableStateOf(false)

    internal fun showVaultKind(kind: VaultKind) {
        vaultKind = kind
        vaultKindChosen = true
    }

    /**
     * Initialize by loading secrets.
     *
     * Users and roles are NOT loaded here — they are only needed by the share
     * dialog and are fetched lazily when it opens, so opening the panel costs
     * a single network round-trip instead of three.
     */
    fun initialize() {
        state = state.copy(canAddAiProviderKey = aiProviderStore != null)
        observeRoleSharePermission()
        if (secretDataProvider != null) {
            loadSecrets()
        }
    }

    /**
     * Keep [SecretManagerState.canShareWithRoles] in step with the signed-in user.
     *
     * Collected rather than read once in [initialize]: the panel is constructed as soon
     * as the plugin registers, which can precede the permission claim landing, and a
     * one-shot read would leave the Roles tab hidden for an admin until they reopened
     * the panel. Both flows are combined because `hasPermission` answers true for an
     * admin regardless of the permission set, so an admin whose claim arrives without
     * a permissions change still needs a recompute.
     */
    private fun observeRoleSharePermission() {
        val auth = authDataProvider ?: return
        permissionJob = scope.launch {
            combine(auth.userPermissions, auth.isAdmin, auth.currentUser) { _, _, user ->
                auth.hasPermission(PERMISSION_SHARE_WITH_ROLE) to user?.id
            }.collect { (canShare, userId) ->
                if (userId != observedUserId) {
                    // A different account on the same panel (sign out, sign in): the cached
                    // people and organisation roles are the previous account's. Neither
                    // account need hold the permission, so no flip would clear them.
                    observedUserId = userId
                    usersLoaded = false
                    usersListFiltered = false
                    usersRequestGeneration++
                    usersSearchJob?.cancel()
                    rolesRpcMissing = false
                    rolesRequestGeneration++
                    state = state.copy(
                        availableUsers = emptyList(),
                        availableRoles = emptyList(),
                        shareRolesError = null,
                        shareDialogError = null,
                        isLoadingUsers = false,
                        isLoadingRoles = false,
                    )
                    if (state.showShareDialog) {
                        loadAvailableRoles()
                        fetchShareUsers(null)
                    }
                }
                if (canShare != state.canShareWithRoles) {
                    state = state.copy(canShareWithRoles = canShare)
                    // The Tab appears the instant the flag flips, so a claim landing while
                    // the dialog is open would otherwise present a pane backed by an empty
                    // availableRoles, with no spinner and no empty state to explain it -
                    // recoverable only by reopening the dialog, with nothing to say so.
                    // Gating the fetch on "the flag settles before any dialog opens" would
                    // assume exactly what the collector exists to deny.
                    // The list depends on the permission (own organisations' roles vs every
                    // role), so a flip invalidates whatever was loaded.
                    // Cleared too: after a revocation the old (global) list must not keep the
                    // Roles tab open or pass canShareWithRole. The generation bump drops any
                    // fetch already in flight under the old permission.
                    rolesRpcMissing = false
                    rolesRequestGeneration++
                    state = state.copy(availableRoles = emptyList(), isLoadingRoles = false, shareRolesError = null)
                    if (state.showShareDialog) {
                        loadAvailableRoles()
                    }
                }
            }
        }
    }

    /**
     * Release panel-scoped resources. Called from the component's `doOnDestroy`.
     *
     * Cancels the permission collector and drops the decrypted secret list rather than
     * waiting for the ViewModel to be collected: the panel is closed, nothing can render
     * it, and holding plaintext credentials past that point buys nothing.
     */
    fun dispose() {
        disposed = true
        secretsRequestGeneration++
        shareRequestGeneration++
        prepareDefinitionGeneration++
        permissionJob?.cancel()
        permissionJob = null
        usersSearchJob?.cancel()
        usersSearchJob = null
        loadJob?.cancel()
        searchJob?.cancel()
        backupJob?.cancel()
        healthJob?.cancel()
        prepareDefinitionJob?.cancel()
        state = state.copy(
            secrets = emptyList(),
            showBackupDialog = false,
            isBackupBusy = false,
            backupError = null,
            secretAccess = emptyMap(),
            healthReport = null,
            healthError = null,
            isCheckingHealth = false,
            selectedSecret = null,
            secretShares = emptyList(),
            secretShareTargets = emptyMap(),
            isOperationInProgress = false,
            // Closing the panel with the AI-provider dialog open would otherwise leave the
            // raw key in state; hideAiProviderKeyDialog() clears it for the same reason.
            aiProviderKeyDraft = "",
        )
    }

    /**
     * Elapsed milliseconds since a System.nanoTime() mark — monotonic, so
     * durations are immune to wall-clock (NTP) jumps.
     */
    private fun elapsedMsSince(startedAtNanos: Long): Long =
        (System.nanoTime() - startedAtNanos) / 1_000_000

    /**
     * Log elapsed time for a data operation so intermittent slow loads are
     * diagnosable from the host console (search for "SecretManager").
     */
    private fun logTiming(operation: String, elapsedMs: Long, outcome: String, failed: Boolean = false) {
        val message = "$operation: ${if (failed) "FAILED ($outcome)" else outcome} in $elapsedMs ms"
        if (failed) {
            logger.warn(LogCategory.NETWORK, message)
        } else {
            logger.info(LogCategory.NETWORK, message)
        }
    }

    /**
     * Check if the provider is available.
     */
    fun isAvailable(): Boolean {
        return secretDataProvider != null
    }

    /**
     * Load all secrets for the current user
     */
    fun loadSecrets() {
        if (disposed) return
        val generation = ++secretsRequestGeneration
        loadJob?.cancel()
        searchJob?.cancel()
        searchJob = null
        state = state.copy(
            isLoading = true,
            // Refresh replaces a paginated load, including its progress state.
            isLoadingMore = false,
            errorMessage = null,
            searchQuery = "",
            currentOffset = 0,
            hasMore = true,
            lastLoadDurationMs = null
        )

        loadJob = scope.launch {
            val startedAt = System.nanoTime()
            val result = secretDataProvider?.getUserSecretsWithAccess(limit = state.pageSize, offset = 0)
            val elapsedMs = elapsedMsSince(startedAt)

            result?.onSuccess { paginatedResult ->
                val secrets = paginatedResult.data.map { it.secret }
                val access = paginatedResult.data.associate { it.secret.id to it.toAccessState() }
                logTiming("getUserSecrets", elapsedMs, "${secrets.size} secrets")
                // Re-check after the round-trip as well as cancelling the job: a provider may
                // convert cancellation into a returned Result, and an older authorization
                // snapshot must never replace a newer one.
                if (disposed || generation != secretsRequestGeneration) return@onSuccess
                state = state.copy(
                    secrets = secrets,
                    secretAccess = access,
                    isLoading = false,
                    currentOffset = secrets.size,
                    hasMore = paginatedResult.hasMore,
                    lastLoadDurationMs = elapsedMs
                )
                closeManagementDialogsIfAccessRevoked()
                // Pre-warm the API-key permission check off the critical open
                // path so the Add menu is populated by the time it's opened
                checkApiKeyPermission()
            }?.onFailure { exception ->
                if (exception is CancellationException || disposed || generation != secretsRequestGeneration) {
                    return@onFailure
                }
                val error = exception.message ?: "Unknown error"
                logTiming("getUserSecrets", elapsedMs, error, failed = true)
                state = state.copy(
                    isLoading = false,
                    errorMessage = error,
                    secretAccess = emptyMap(),
                )
                closeManagementDialogsIfAccessRevoked()
            }
        }
    }

    /**
     * Load more secrets (pagination)
     */
    fun loadMoreSecrets() {
        if (state.isLoadingMore || !state.hasMore || state.isLoading || state.searchQuery.isNotBlank()) {
            return
        }
        if (searchJob?.isActive == true) {
            return
        }

        val generation = ++secretsRequestGeneration
        loadJob?.cancel()
        val offset = state.currentOffset
        state = state.copy(isLoadingMore = true)

        loadJob = scope.launch {
            val startedAt = System.nanoTime()
            val result = secretDataProvider?.getUserSecretsWithAccess(
                limit = state.pageSize,
                offset = offset
            )
            val elapsedMs = elapsedMsSince(startedAt)

            result?.onSuccess { paginatedResult ->
                val newSecrets = paginatedResult.data.map { it.secret }
                val newAccess = paginatedResult.data.associate { it.secret.id to it.toAccessState() }
                logTiming("getUserSecrets(offset=$offset)", elapsedMs, "${newSecrets.size} secrets")
                if (disposed || generation != secretsRequestGeneration) return@onSuccess
                state = state.copy(
                    secrets = state.secrets + newSecrets,
                    secretAccess = state.secretAccess + newAccess,
                    isLoadingMore = false,
                    currentOffset = offset + newSecrets.size,
                    hasMore = paginatedResult.hasMore,
                    lastLoadDurationMs = elapsedMs
                )
                closeManagementDialogsIfAccessRevoked()
            }?.onFailure { exception ->
                if (exception is CancellationException || disposed || generation != secretsRequestGeneration) {
                    return@onFailure
                }
                val error = exception.message ?: "Unknown error"
                logTiming("getUserSecrets(offset=$offset)", elapsedMs, error, failed = true)
                state = state.copy(
                    isLoadingMore = false,
                    errorMessage = error
                )
            }
        }
    }

    /**
     * Search secrets by website or username
     */
    fun searchSecrets(query: String) {
        val generation = ++secretsRequestGeneration
        loadJob?.cancel()
        loadJob = null
        searchJob?.cancel()

        state = state.copy(
            searchQuery = query,
            isLoading = true,
            isLoadingMore = false,
            errorMessage = null,
            currentOffset = 0,
            hasMore = false,
            lastLoadDurationMs = null
        )

        if (query.isBlank()) {
            searchJob = null
            loadSecrets()
            return
        }

        searchJob = scope.launch {
            val startedAt = System.nanoTime()
            val result = secretDataProvider?.searchSecretsWithAccess(query = query, limit = 100, offset = 0)
            val elapsedMs = elapsedMsSince(startedAt)

            result?.onSuccess { paginatedResult ->
                val secrets = paginatedResult.data.map { it.secret }
                val access = paginatedResult.data.associate { it.secret.id to it.toAccessState() }
                logTiming("searchSecrets", elapsedMs, "${secrets.size} secrets")
                // Same reason as loadSecrets: `?.onFailure { if (exception is
                // CancellationException) ... }` below is this code conceding the provider can
                // hand cancellation back as a returned Result rather than throwing at the
                // suspension point. Where it does, the resumption is not cancelled and there
                // is no suspension point before this write, so searchJob?.cancel() alone does
                // not stop the decrypted list landing after dispose.
                if (disposed || generation != secretsRequestGeneration) return@onSuccess
                state = state.copy(
                    secrets = secrets,
                    // Replace rather than merge: keeping an entry from the previous result can
                    // retain a now-revoked canManage=true decision for an id returned by neither
                    // the current search nor its authorization snapshot.
                    secretAccess = access,
                    isLoading = false,
                    isLoadingMore = false,
                    currentOffset = 0,
                    hasMore = false,
                    lastLoadDurationMs = elapsedMs
                )
                closeManagementDialogsIfAccessRevoked()
            }?.onFailure { exception ->
                if (exception is CancellationException || disposed || generation != secretsRequestGeneration) {
                    return@onFailure
                }
                val error = exception.message ?: "Unknown error"
                logTiming("searchSecrets", elapsedMs, error, failed = true)
                state = state.copy(
                    isLoading = false,
                    isLoadingMore = false,
                    errorMessage = error,
                    secretAccess = emptyMap(),
                )
                closeManagementDialogsIfAccessRevoked()
            }
        }
    }

    fun showCreateDialog() {
        state = state.copy(showCreateDialog = true, selectedSecret = null)
    }

    fun hideCreateDialog() {
        state = state.copy(showCreateDialog = false)
    }

    /**
     * Run a local vault-health check (reused and weak passwords) over the whole
     * personal vault. Analysis is local; only vault reads use the provider.
     * Cancels any in-flight check first.
     */
    fun runVaultHealthCheck() {
        if (disposed) return
        val provider = secretDataProvider ?: return
        val generation = ++healthGeneration
        healthJob?.cancel()
        state = state.copy(isCheckingHealth = true, healthReport = null, healthError = null)
        healthJob =
            scope.launch {
                val thisJob = kotlin.coroutines.coroutineContext[Job]
                runCatching { VaultHealthScanner.scan(provider) }
                    .onSuccess { report ->
                        if (!disposed && thisJob?.isActive == true) state = state.copy(healthReport = report, isCheckingHealth = false)
                    }.onFailure { error ->
                        if (error is CancellationException) return@onFailure
                        if (!disposed && thisJob?.isActive == true) {
                            state =
                                state.copy(
                                    isCheckingHealth = false,
                                    healthError = "Vault health check failed. ${if (error is VaultHealthScanException || error is PersonalVaultOwnershipException) error.message else "Try again."}",
                                )
                        }
                    }
            }.also { job ->
                job.invokeOnCompletion {
                    if (!disposed && healthGeneration == generation) state = state.copy(isCheckingHealth = false)
                }
            }
    }

    fun showBackupDialog() {
        if (disposed || state.isBackupBusy) return
        state = state.copy(showBackupDialog = true, backupStatus = null, backupError = null)
    }

    fun hideBackupDialog() {
        state = state.copy(showBackupDialog = false)
    }

    /** Export verified personal-owned secrets to a file only [passphrase] can open. */
    fun exportVaultToFile(
        file: File,
        passphrase: CharArray,
    ) {
        val provider = secretDataProvider
        if (provider == null || disposed || state.isBackupBusy) {
            passphrase.fill('\u0000')
            return
        }
        val generation = ++backupGeneration
        state = state.copy(isBackupBusy = true, backupStatus = null, backupError = null)
        backupJob =
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val bytes = VaultBackupService.exportVault(provider, passphrase)
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val context = kotlinx.coroutines.currentCoroutineContext()
                        VaultBackupFiles.write(file, bytes) { context.ensureActive() }
                    }
                }.onSuccess {
                    if (!disposed) state = state.copy(isBackupBusy = false, backupStatus = "Backup saved to ${file.name}")
                }.onFailure { error ->
                    if (error is CancellationException) return@onFailure
                    if (!disposed) {
                        state = state.copy(isBackupBusy = false, backupError = if (error is PersonalVaultOwnershipException) error.message else "Backup failed. Check the destination file and vault access before trying again.")
                    }
                }
            }.also { job ->
                job.invokeOnCompletion {
                    passphrase.fill('\u0000')
                    if (!disposed && backupGeneration == generation) state = state.copy(isBackupBusy = false)
                }
            }
    }

    /** Restore entries from an encrypted backup [file], skipping ones already present. */
    fun importVaultFromFile(
        file: File,
        passphrase: CharArray,
    ) {
        val provider = secretDataProvider
        if (provider == null || disposed || state.isBackupBusy) {
            passphrase.fill('\u0000')
            return
        }
        val generation = ++backupGeneration
        state = state.copy(isBackupBusy = true, backupStatus = null, backupError = null)
        backupJob =
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        val bytes = VaultBackupFiles.read(file)
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        VaultBackupService.importVault(bytes, passphrase, provider)
                    }
                }.onSuccess { outcome ->
                    if (!disposed) {
                        state =
                            state.copy(
                                isBackupBusy = false,
                                backupStatus =
                                    "Restored ${outcome.imported}, skipped ${outcome.skipped}, failed ${outcome.failed}. " +
                                        "${outcome.unsupportedTwofa} entries with 2FA seeds could not be restored.",
                            )
                        loadSecrets()
                    }
                }.onFailure { error ->
                    if (error is CancellationException) return@onFailure
                    if (!disposed) {
                        state = state.copy(isBackupBusy = false, backupError = if (error is PersonalVaultOwnershipException) error.message else "Restore failed. Check the passphrase, backup format and vault access. Some entries may already have been restored.")
                    }
                }
            }.also { job ->
                job.invokeOnCompletion {
                    passphrase.fill('\u0000')
                    if (!disposed && backupGeneration == generation) state = state.copy(isBackupBusy = false)
                }
            }
    }

    fun showEditDialog(secret: SecretEntryData) {
        if (refuseUnmanaged(secret.id, "edit")) return
        state = state.copy(showEditDialog = true, selectedSecret = secret)
    }

    fun hideEditDialog() {
        state = state.copy(showEditDialog = false, selectedSecret = null)
    }

    fun showDeleteDialog(secret: SecretEntryData) {
        if (refuseUnmanaged(secret.id, "delete")) return
        state = state.copy(showDeleteDialog = true, selectedSecret = secret)
    }

    fun hideDeleteDialog() {
        state = state.copy(showDeleteDialog = false, selectedSecret = null)
    }

    // ==================== AI provider keys ====================

    /** True when [secret] is AI provider configuration rather than a password entry. */
    fun isAiProviderSecret(secret: SecretEntryData): Boolean =
        secret.tags.contains(ProviderCredentialStore.TAG_AI_PROVIDER)

    fun aiProviderId(secret: SecretEntryData): String? =
        ProviderRegistry.storedProviderId(secret.website, secret.tags)

    /** Display name for an AI provider entry, falling back to the stored website value. */
    fun aiProviderDisplayName(secret: SecretEntryData): String =
        aiProviderId(secret)?.let(ProviderRegistry::find)?.displayName ?: secret.website

    /**
     * Open the provider-key dialog, then load which providers already have a credential.
     *
     * The dialog needs this to tell adding from changing: without it, a provider whose key
     * is already stored looks identical to one that has none, and saving silently replaces
     * a working key with no warning.
     */
    fun showAiProviderKeyDialog() {
        state = state.copy(
            showAiProviderKeyDialog = true,
            aiProviderKeyProviderId = ProviderRegistry.default.id,
            aiProviderKeyDraft = "",
            errorMessage = null
        )

        val store = aiProviderStore ?: return
        scope.launch {
            val sources =
                store.loadAll().connections.mapValues { (_, connection) -> connection.source }

            // Pre-select the first provider that has no key yet, since adding is the
            // common case; changing an existing one is then an explicit pick.
            // Over the same list the dialog offers, or this pre-selects a provider the user
            // cannot then see in the picker.
            val firstUnset = ProviderRegistry.userKeyed
                .firstOrNull { (sources[it.id] ?: CredentialSource.NONE) == CredentialSource.NONE }
                ?.id

            // Only pre-select if the user hasn't chosen in the meantime. loadAll() pages the
            // whole store, so on a large one this lands well after the dialog is usable and
            // would otherwise overwrite an explicit pick.
            val userHasPicked = state.aiProviderKeyProviderId != ProviderRegistry.default.id ||
                state.aiProviderKeyDraft.isNotEmpty()

            state = state.copy(
                aiProviderSources = sources,
                aiProviderKeyProviderId =
                    if (userHasPicked) {
                        state.aiProviderKeyProviderId
                    } else {
                        firstUnset ?: state.aiProviderKeyProviderId
                    }
            )
        }
    }

    fun hideAiProviderKeyDialog() {
        // errorMessage is shared panel state, so a failed save would otherwise leave its
        // banner behind after the dialog it belonged to is gone.
        // Clear the draft on close so key material doesn't linger in state.
        state = state.copy(showAiProviderKeyDialog = false, aiProviderKeyDraft = "", errorMessage = null)
    }

    fun setAiProviderKeyProvider(providerId: String) {
        state = state.copy(aiProviderKeyProviderId = providerId, errorMessage = null)
    }

    fun setAiProviderKeyDraft(value: String) {
        state = state.copy(aiProviderKeyDraft = value, errorMessage = null)
    }

    /**
     * Save the entered key through [ProviderCredentialStore] rather than `createSecret`,
     * so it lands with the tags, website and notes shape the AI Providers panel reads —
     * a hand-rolled secret would not be recognised as provider configuration.
     */
    fun saveAiProviderKey() {
        val store = aiProviderStore ?: return
        val providerId = state.aiProviderKeyProviderId
        val key = state.aiProviderKeyDraft.trim()
        if (key.isBlank()) {
            state = state.copy(errorMessage = "Enter an API key first.")
            return
        }

        scope.launch {
            state = state.copy(isOperationInProgress = true)
            store.saveKey(providerId, key)
                .onSuccess {
                    state = state.copy(
                        isOperationInProgress = false,
                        showAiProviderKeyDialog = false,
                        aiProviderKeyDraft = "",
                        errorMessage = null,
                        aiProviderSources = state.aiProviderSources +
                            (providerId to CredentialSource.STORED)
                    )
                    showVaultKind(VaultKind.KEY)
                    loadSecrets()
                }
                .onFailure { error ->
                    state = state.copy(
                        isOperationInProgress = false,
                        errorMessage = error.message ?: "Could not save the provider key."
                    )
                }
        }
    }

    /**
     * Create the canonical BOSS AI definition, or upgrade the matching inert entry
     * someone already entered by hand. Sharing remains an explicit second action on
     * the resulting card so the existing permission-checked share dialog owns targets.
     */
    fun prepareBossAiProviderDefinition() {
        if (disposed) return
        val provider = secretDataProvider ?: return
        val generation = ++prepareDefinitionGeneration
        prepareDefinitionJob?.cancel()
        state = state.copy(isOperationInProgress = true, errorMessage = null)
        prepareDefinitionJob = scope.launch {
            val result = provider.searchSecretsWithAccess(SharedProviderDefinition.BOSS_AI_WEBSITE, limit = 50)
            kotlin.coroutines.coroutineContext.ensureActive()
            if (disposed || generation != prepareDefinitionGeneration) return@launch
            val candidates = result
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    state = state.copy(
                        isOperationInProgress = false,
                        errorMessage = error.message ?: "Could not look for an existing BOSS AI definition.",
                    )
                    return@launch
                }
                .data
                .filter {
                    it.secret.website == SharedProviderDefinition.BOSS_AI_WEBSITE &&
                        it.secret.username == SharedProviderDefinition.BOSS_AI_USERNAME
                }

            if (candidates.size > 1) {
                state = state.copy(
                    isOperationInProgress = false,
                    errorMessage = "More than one BOSS AI definition exists. Remove duplicates before publishing.",
                )
                return@launch
            }

            // This fresh search may find an organisation entry absent from the current UI
            // page. Its explicit server decision, not the UI cache or creator id, authorizes
            // upgrading that existing definition. Legacy/default metadata fails closed.
            val write = candidates.singleOrNull()?.let { existing ->
                if (!existing.canManage) {
                    state = state.copy(
                        isOperationInProgress = false,
                        errorMessage = "You cannot manage the existing BOSS AI definition.",
                    )
                    return@launch
                }
                managedProviderUpdate(existing.secret).fold(
                    onSuccess = { provider.updateSecret(it) },
                    onFailure = { Result.failure(it) },
                )
            } ?: provider.createSecret(bossAiDefinitionRequest())

            kotlin.coroutines.coroutineContext.ensureActive()
            if (disposed || generation != prepareDefinitionGeneration) return@launch
            write.onSuccess {
                aiProviderStore?.invalidate()
                state = state.copy(isOperationInProgress = false, errorMessage = null)
                loadSecrets()
            }.onFailure { error ->
                state = state.copy(
                    isOperationInProgress = false,
                    errorMessage = error.message ?: "Could not prepare the BOSS AI definition.",
                )
            }
        }.also { job ->
            job.invokeOnCompletion {
                if (!disposed && generation == prepareDefinitionGeneration) {
                    state = state.copy(isOperationInProgress = false)
                }
            }
        }
    }

    /**
     * Open the selected provider's key console in a BOSS tab.
     *
     * Same affordance as the AI Providers settings panel, so the dialog isn't a dead end
     * for someone who doesn't have a key yet.
     */
    fun openAiProviderConsole() {
        val descriptor = ProviderRegistry.findOrDefault(state.aiProviderKeyProviderId)
        val url = descriptor.consoleUrl
        if (url == null) {
            state = state.copy(errorMessage = "${descriptor.displayName} has no key console.")
            return
        }
        val operations = splitViewOperations
        if (operations == null) {
            state = state.copy(errorMessage = "Open $url to create a key.")
            return
        }
        runCatching {
            operations.openUrlInActivePanel(url, "${descriptor.displayName} API keys", forceNewTab = true)
        }.onFailure {
            state = state.copy(errorMessage = "Open $url to create a key.")
        }
    }

    fun showShareDialog(secret: SecretEntryData) {
        if (refuseUnmanaged(secret.id, "share")) return
        state = state.copy(
            showShareDialog = true,
            selectedSecret = secret,
            secretShares = emptyList(),
            secretShareTargets = emptyMap(),
            isLoadingShares = false,
            shareDialogError = null,
            shareRolesError = null,
        )
        loadSecretShares(secret.id)
        // People are fetched lazily on first dialog open (see initialize).
        // Their loaded flag avoids re-fetching a legitimately empty list. A reload
        // is also needed when a previous search left a filtered subset behind.
        if ((!usersLoaded || usersListFiltered) && !state.isLoadingUsers) {
            loadAvailableUsers()
        }
        // Fetched for everyone: any member may share with their own organisations' roles
        // (BossConsole 20261215120000), so the Roles tab no longer depends on the global
        // permission alone. Refresh even successful empty results on each opening: joining
        // or leaving an organisation need not change the account or global permission.
        // A new request supersedes any earlier opening's unfinished request.
        if (!rolesRpcMissing) {
            loadAvailableRoles()
        }
    }

    fun hideShareDialog() {
        shareRequestGeneration++
        rolesRequestGeneration++
        state = state.copy(
            showShareDialog = false,
            selectedSecret = null,
            secretShares = emptyList(),
            secretShareTargets = emptyMap(),
            isLoadingShares = false,
            shareDialogError = null,
            shareRolesError = null,
            availableRoles = emptyList(),
            isLoadingRoles = false,
        )
    }

    /**
     * A share-dialog failure goes in the dialog, where the person is looking. `errorMessage`
     * renders in the panel body BEHIND the modal: live-tested 2026-12-15, a failed search left the
     * previous results on screen with no word of the failure, and closing the dialog then showed
     * a raw "RPC ... HTTP 500" page. With no dialog open it is the panel's error as before.
     */
    private fun shareFailure(message: String) {
        state = if (state.showShareDialog) state.copy(shareDialogError = message) else state.copy(errorMessage = message)
    }

    /**
     * Create a new secret
     */
    fun createSecret(request: CreateSecretRequestData) {
        state = state.copy(isOperationInProgress = true)

        scope.launch {
            val result = secretDataProvider?.createSecret(request)
            // The AI provider cache is keyed off these same secrets; without this a
            // deleted or hand-edited ai-provider entry keeps being served to other
            // plugins (and shown as connected) for the rest of the session.
            aiProviderStore?.invalidate()

            result?.onSuccess {
                state = state.copy(isOperationInProgress = false)
                showVaultKind(VaultRows.classify(request.website, request.username, request.notes, request.tags).kind)
                hideCreateDialog()
                loadSecrets()
            }?.onFailure { exception ->
                state = state.copy(
                    isOperationInProgress = false,
                    errorMessage = exception.message ?: "Unknown error"
                )
            }
        }
    }

    /**
     * Update an existing secret
     */
    fun updateSecret(request: UpdateSecretRequestData) {
        if (refuseUnmanaged(request.secretId, "update")) return
        state = state.copy(isOperationInProgress = true)

        scope.launch {
            val result = secretDataProvider?.updateSecret(request)
            // The AI provider cache is keyed off these same secrets; without this a
            // deleted or hand-edited ai-provider entry keeps being served to other
            // plugins (and shown as connected) for the rest of the session.
            aiProviderStore?.invalidate()

            result?.onSuccess {
                state = state.copy(isOperationInProgress = false)
                hideEditDialog()
                loadSecrets()
            }?.onFailure { exception ->
                state = state.copy(
                    isOperationInProgress = false,
                    errorMessage = exception.message ?: "Unknown error"
                )
            }
        }
    }

    /**
     * Delete a secret
     */
    fun deleteSecret(secretId: String) {
        if (refuseUnmanaged(secretId, "delete")) return
        state = state.copy(isOperationInProgress = true)

        scope.launch {
            val result = secretDataProvider?.deleteSecret(secretId)
            // The AI provider cache is keyed off these same secrets; without this a
            // deleted or hand-edited ai-provider entry keeps being served to other
            // plugins (and shown as connected) for the rest of the session.
            aiProviderStore?.invalidate()

            result?.onSuccess {
                state = state.copy(isOperationInProgress = false)
                hideDeleteDialog()
                state = state.copy(
                    secrets = state.secrets.filter { it.id != secretId },
                    secretAccess = state.secretAccess - secretId,
                )
            }?.onFailure { exception ->
                state = state.copy(
                    isOperationInProgress = false,
                    errorMessage = exception.message ?: "Unknown error"
                )
            }
        }
    }

    // Generation token: bumped per copy so only the latest copy's timer may clear
    private var clipboardCopyGeneration = 0L

    /**
     * Copy a secret's password/API key to the clipboard, then best-effort
     * clear it after a delay. Runs in the ViewModel scope so the pending
     * clear survives the card scrolling out of composition. The clear only
     * fires from the most recent copy's timer, and only if the clipboard
     * still holds that value — so re-copies get their full window and
     * anything the user copied afterwards is never clobbered.
     *
     * Known limits of the mitigation: if the panel scope is cancelled
     * (panel closed, app quit) before the delay elapses, the clear never
     * runs; and OS clipboard-history managers may retain the value
     * regardless. Copying to the system clipboard is inherently exposed.
     */
    fun copyPasswordToClipboard(secret: SecretEntryData, clipboard: ClipboardManager) {
        // Card numbers and security codes never leave the panel.
        if (VaultRows.isPayment(secret.website, secret.tags)) return
        val copied = secret.password
        val generation = ++clipboardCopyGeneration
        clipboard.setText(AnnotatedString(copied))
        scope.launch {
            delay(CLIPBOARD_CLEAR_DELAY_MS)
            if (generation == clipboardCopyGeneration && clipboard.getText()?.text == copied) {
                clipboard.setText(AnnotatedString(""))
            }
        }
    }

    /**
     * Copy the CURRENT authenticator code for a stored TOTP seed, generated at copy time
     * from [TotpCode], then wiped from the clipboard on the same policy as a password.
     *
     * The code is generated fresh here rather than taken from what the row shows, so a copy
     * always lands on the code that is live at the instant of the click - the row ticks each
     * second and the two could otherwise disagree across a rollover. Returns false and copies
     * nothing when the entry has no usable TOTP seed, so a caller only offers this where it
     * applies.
     */
    fun copyTotpCodeToClipboard(secret: SecretEntryData, clipboard: ClipboardManager): Boolean {
        val copied = TotpCode.reading(secret.metadata, unixTimeSeconds())?.code ?: return false
        val generation = ++clipboardCopyGeneration
        clipboard.setText(AnnotatedString(copied))
        scope.launch {
            delay(CLIPBOARD_CLEAR_DELAY_MS)
            if (generation == clipboardCopyGeneration && clipboard.getText()?.text == copied) {
                clipboard.setText(AnnotatedString(""))
            }
        }
        return true
    }

    fun togglePasswordVisibility(secretId: String) {
        if (state.secrets.any { it.id == secretId && VaultRows.isPayment(it.website, it.tags) }) return
        val current = state.visiblePasswordIds
        state = if (current.contains(secretId)) {
            state.copy(visiblePasswordIds = current - secretId)
        } else {
            state.copy(visiblePasswordIds = current + secretId)
        }
    }

    fun toggleMetadataExpanded(secretId: String) {
        val current = state.expandedSecretIds
        state = if (current.contains(secretId)) {
            state.copy(expandedSecretIds = current - secretId)
        } else {
            state.copy(expandedSecretIds = current + secretId)
        }
    }

    fun reportAiProviderUnavailable() {
        state = state.copy(errorMessage = "This AI provider is unavailable. Refresh or check that AI support is loaded.")
    }

    fun clearError() {
        state = state.copy(errorMessage = null)
    }

    /** Server-published access for a row; an absent decision is always read-only. */
    fun accessFor(secretId: String): SecretAccessState =
        state.secretAccess[secretId] ?: SecretAccessState.READ_ONLY

    /** The single policy check used by both rendering and every mutation entry point. */
    fun canManageSecret(secretId: String): Boolean = accessFor(secretId).canManage

    private fun refuseUnmanaged(secretId: String, operation: String): Boolean {
        if (canManageSecret(secretId)) return false
        logger.warn(
            LogCategory.SYSTEM,
            "Refusing $operation for secret without server-authoritative management access",
            mapOf("secretId" to secretId),
        )
        return true
    }

    private fun closeManagementDialogsIfAccessRevoked() {
        val selectedId = state.selectedSecret?.id ?: return
        if (canManageSecret(selectedId)) return
        shareRequestGeneration++
        state = state.copy(
            showEditDialog = false,
            showDeleteDialog = false,
            showShareDialog = false,
            selectedSecret = null,
            secretShares = emptyList(),
            secretShareTargets = emptyMap(),
            isLoadingShares = false,
        )
    }

    fun loadSecretShares(secretId: String) {
        // A mutation can finish after its dialog closed or another secret was opened.
        // It must not invalidate that dialog's request or leave an orphaned spinner.
        if (disposed || !state.showShareDialog || state.selectedSecret?.id != secretId ||
            !canManageSecret(secretId)
        ) return
        val generation = ++shareRequestGeneration
        state = state.copy(isLoadingShares = true)

        scope.launch {
            val startedAt = System.nanoTime()
            val result = secretDataProvider?.getSecretSharesWithTargets(secretId)

            result?.onSuccess { targetedShares ->
                if (
                    disposed ||
                    generation != shareRequestGeneration ||
                    state.selectedSecret?.id != secretId
                ) {
                    return@onSuccess
                }
                logTiming("getSecretShares", elapsedMsSince(startedAt), "${targetedShares.size} shares")
                state = state.copy(
                    secretShares = targetedShares.map { it.share },
                    secretShareTargets = targetedShares.associate { target ->
                        target.share.shareId to SecretShareTargetState(
                            orgId = target.sharedWithOrgId,
                            orgSlug = target.sharedWithOrgSlug,
                        )
                    },
                    isLoadingShares = false,
                )
            }?.onFailure { exception ->
                if (exception is CancellationException || disposed || generation != shareRequestGeneration) {
                    return@onFailure
                }
                val error = exception.message ?: "Unknown error"
                logTiming("getSecretShares", elapsedMsSince(startedAt), error, failed = true)
                state = state.copy(isLoadingShares = false)
                shareFailure(ShareTargets.friendlyError(error, "Couldn't load who this is shared with."))
            }
        }
    }

    fun shareSecret(request: ShareSecretRequestData) {
        if (refuseUnmanaged(request.secretId, "share")) return
        // Defence in depth. `share_secret` refuses an ungranted role target server-side and
        // the dialog is the only caller, but that makes the invariant rest on the UI being
        // the sole entry point. Checked here so it holds for any future caller too.
        val roleId = request.targetRoleId
        if (roleId != null && !state.canShareWithRole(roleId)) {
            // Log and return without touching state. `errorMessage` renders in the panel
            // body *behind* the modal, so the user would see nothing now and an error page
            // after closing; and clearing isOperationInProgress here would stomp a flag this
            // call never set, killing the spinner of a genuinely in-flight operation.
            // Unreachable from the UI (only offered roles are listed) - this exists for a future caller.
            logger.warn(LogCategory.SYSTEM, "Refusing a role share outside the offered roles without $PERMISSION_SHARE_WITH_ROLE")
            return
        }

        state = state.copy(isOperationInProgress = true, shareDialogError = null)

        scope.launch {
            val result = secretDataProvider?.shareSecret(request)

            result?.onSuccess {
                state = state.copy(isOperationInProgress = false)
                loadSecretShares(request.secretId)
            }?.onFailure { exception ->
                state = state.copy(isOperationInProgress = false)
                shareFailure(ShareTargets.friendlyError(exception.message, "Couldn't share. Try again."))
            }
        }
    }

    fun unshareSecret(secretId: String, userId: String? = null, roleId: String? = null) {
        if (refuseUnmanaged(secretId, "revoke share")) return
        state = state.copy(isOperationInProgress = true, shareDialogError = null)

        scope.launch {
            val request = UnshareSecretRequestData(
                secretId = secretId,
                targetUserId = userId,
                targetRoleId = roleId
            )

            val result = secretDataProvider?.unshareSecret(request)

            result?.onSuccess {
                state = state.copy(isOperationInProgress = false)
                loadSecretShares(secretId)
            }?.onFailure { exception ->
                state = state.copy(isOperationInProgress = false)
                shareFailure(ShareTargets.friendlyError(exception.message, "Couldn't remove access. Try again."))
            }
        }
    }

    fun loadAvailableUsers() = fetchShareUsers(query = null)

    fun searchUsersForSharing(query: String) = fetchShareUsers(query)

    /**
     * Teammates from `list_shareable_recipients`, merged with `users_with_roles` (which an
     * admin can read in full and a plain user only for their own row). Using the view
     * alone was the "No users found" bug for every non-admin. See [ShareTargets].
     */
    private fun fetchShareUsers(query: String?) {
        val provider = supabaseDataProvider
        if (provider == null) {
            state = state.copy(isLoadingUsers = false)
            return
        }
        state = state.copy(isLoadingUsers = true)
        val q = query?.trim().orEmpty()
        // Each keystroke searches; only the newest search may write the list, or a slow
        // answer for "er" lands after the one for "erin" and shows the wrong people.
        val generation = ++usersRequestGeneration

        usersSearchJob?.cancel()
        usersSearchJob = scope.launch {
            val startedAt = System.nanoTime()
            // Independent reads, asked together: one round trip per keystroke, not two.
            val recipientsCall = async { settled { provider.rpc(ShareTargets.RECIPIENTS_RPC, ShareTargets.recipientsParams(q)) } }
            val directoryCall = async {
                settled {
                    provider.select(
                        table = "users_with_roles",
                        columns = "id,email",
                        filters = if (q.isEmpty()) emptyList() else listOf(QueryFilter("email", FilterOperator.ILIKE, ShareTargets.ilikeContains(q))),
                        range = QueryRange(0, ShareTargets.PAGE - 1L)
                    )
                }
            }
            val recipients = recipientsCall.await()
            val directory = directoryCall.await()
            val users = ShareTargets.mergeUsers(
                // An admin reads the whole view, so on a backend without the RPC (an older
                // deployment, not an outage) the view alone is a complete answer. For anyone
                // else it only ever holds their own row, so a missing RPC stays a failure.
                recipients = recipients.getOrNull()?.let(ShareTargets::parseRecipients)
                    ?: emptyList<ShareUserRow>().takeIf {
                        authDataProvider?.isAdmin?.value == true &&
                            ShareTargets.isMissingFunction(recipients.exceptionOrNull()?.message)
                    },
                directory = directory.getOrNull()?.let(ShareTargets::parseDirectory),
                selfId = authDataProvider?.currentUser?.value?.id,
            )
            if (generation != usersRequestGeneration) return@launch
            if (users == null) {
                val error = recipients.exceptionOrNull()?.message
                    ?: recipients.getOrNull()?.let(ShareTargets::failureReason)
                    ?: directory.exceptionOrNull()?.message
                    ?: "Couldn't search users."
                logTiming("share users", elapsedMsSince(startedAt), error, failed = true)
                // Clear the list: the previous search's people under a new query read as its answer.
                usersLoaded = false
                state = state.copy(isLoadingUsers = false, availableUsers = emptyList())
                shareFailure(ShareTargets.friendlyError(error, "Couldn't search people right now. Check your connection and try again."))
                return@launch
            }
            logTiming("share users", elapsedMsSince(startedAt), "${users.size} users")
            usersLoaded = true
            usersListFiltered = q.isNotEmpty()
            state = state.copy(availableUsers = users, isLoadingUsers = false, shareDialogError = null)
        }
    }

    /**
     * Roles the caller may share with: their organisations' roles for anyone, every role for
     * a `secret.share.role` holder (`list_shareable_secret_roles`). On a backend without that
     * RPC only a permission holder gets a list, the full `roles` table as before.
     */
    fun loadAvailableRoles() {
        // Without this, a null supabaseDataProvider (documented optional) would leave the
        // Roles tab spinning forever, and observeRoleSharePermission's kick is gated on
        // !isLoadingRoles, so a later permission grant could never retry it.
        val provider = supabaseDataProvider
        if (provider == null) {
            state = state.copy(isLoadingRoles = false)
            return
        }
        state = state.copy(availableRoles = emptyList(), isLoadingRoles = true)
        // The list depends on the permission: an answer that lands after the permission
        // flipped belongs to the old one and is dropped (observeRoleSharePermission bumps this).
        val generation = ++rolesRequestGeneration

        scope.launch {
            val startedAt = System.nanoTime()
            val reply = settled { provider.rpc(ShareTargets.ROLES_RPC, "{}") }
            if (disposed || generation != rolesRequestGeneration) return@launch
            val shareable = reply.getOrNull()?.let(ShareTargets::parseShareableRoles)
            if (shareable != null) {
                logTiming("rpc(${ShareTargets.ROLES_RPC})", elapsedMsSince(startedAt), "${shareable.size} roles")
                rolesRpcMissing = false
                state = state.copy(availableRoles = shareable, isLoadingRoles = false, shareRolesError = null)
                return@launch
            }
            val missing = ShareTargets.isMissingFunction(reply.exceptionOrNull()?.message)
            if (missing && !state.canShareWithRoles) {
                rolesRpcMissing = true
                state = state.copy(availableRoles = emptyList(), isLoadingRoles = false, shareRolesError = null)
                return@launch
            }
            // Only a missing RPC permits the legacy full-table fallback. Auth, transport and
            // malformed replies remain failures, even if another lookup happens to succeed.
            val fallback = if (missing && state.canShareWithRoles) {
                settled { provider.select(table = "roles", columns = "id,name,description") }
            } else null
            if (disposed || generation != rolesRequestGeneration) return@launch
            val roles = fallback?.getOrNull()?.let {
                runCatching { json.decodeFromString<List<ShareRoleRow>>(it) }.getOrNull()
            }
            if (roles != null) {
                rolesRpcMissing = false
                state = state.copy(availableRoles = roles, isLoadingRoles = false, shareRolesError = null)
            } else {
                val error = fallback?.exceptionOrNull()?.message ?: reply.exceptionOrNull()?.message
                    ?: reply.getOrNull()?.let(ShareTargets::failureReason)
                logTiming("share roles", elapsedMsSince(startedAt), "lookup failed", failed = true)
                rolesRpcMissing = false
                state = state.copy(
                    availableRoles = emptyList(), isLoadingRoles = false,
                    shareRolesError = ShareTargets.friendlyError(error, "Couldn't load roles. Try again."),
                )
            }
        }
    }

    // ============================================================================
    // Plugin Store API Key Management
    // ============================================================================

    /**
     * Check if the current user can manage API keys.
     *
     * Kept off the panel's critical open path: pre-warmed after the first
     * successful secrets load, with the Add dropdown's open as a fallback
     * trigger. Runs at most once; a failed check allows a retry.
     */
    fun checkApiKeyPermission() {
        if (apiKeyPermissionChecked) return
        apiKeyPermissionChecked = true // also dedupes concurrent triggers
        scope.launch {
            val canManage = try {
                pluginStoreApiKeyProvider?.canManageApiKeys() ?: false
            } catch (e: CancellationException) {
                apiKeyPermissionChecked = false
                throw e
            } catch (e: Exception) {
                logger.warn(LogCategory.NETWORK, "canManageApiKeys FAILED: ${e.message}")
                apiKeyPermissionChecked = false // allow the next trigger to retry
                return@launch
            }
            state = state.copy(canManageApiKeys = canManage)
        }
    }

    /**
     * Show the Create API Key dialog.
     */
    fun showCreateApiKeyDialog() {
        state = state.copy(showCreateApiKeyDialog = true)
    }

    /**
     * Hide the Create API Key dialog.
     */
    fun hideCreateApiKeyDialog() {
        state = state.copy(
            showCreateApiKeyDialog = false,
            apiKeyCreatedSuccessfully = false
        )
    }

    /**
     * Load all API keys for the current user.
     */
    fun loadApiKeys() {
        if (pluginStoreApiKeyProvider == null) return

        state = state.copy(isLoadingApiKeys = true)

        scope.launch {
            val result = pluginStoreApiKeyProvider.listApiKeys()

            result.onSuccess { keys ->
                state = state.copy(
                    apiKeys = keys,
                    isLoadingApiKeys = false
                )
            }.onFailure { exception ->
                state = state.copy(
                    isLoadingApiKeys = false,
                    errorMessage = exception.message ?: "Failed to load publish keys"
                )
            }
        }
    }

    /**
     * Create a new API key and automatically store it as a secret.
     *
     * @param name Display name for the key
     * @param scopes List of scopes
     * @param expiresInDays Optional expiration in days
     */
    fun createApiKey(
        name: String,
        scopes: List<String> = listOf("publish", "version", "finalize"),
        expiresInDays: Int? = null
    ) {
        if (pluginStoreApiKeyProvider == null) return

        state = state.copy(isOperationInProgress = true)

        scope.launch {
            val result = pluginStoreApiKeyProvider.createApiKey(name, scopes, expiresInDays)

            result.onSuccess { creationResult ->
                // Automatically store the publish key as a secret
                val secretRequest = CreateSecretRequestData(
                    website = "boss_plugin_store_api_key",
                    username = name,
                    password = creationResult.apiKey,
                    notes = "Plugin Store publish key\nScopes: ${scopes.joinToString(", ")}" +
                            (expiresInDays?.let { "\nExpires in: $it days" } ?: ""),
                    tags = listOf("api_key")
                )

                val secretResult = secretDataProvider?.createSecret(secretRequest)

                secretResult?.onSuccess {
                    state = state.copy(
                        isOperationInProgress = false,
                        apiKeyCreatedSuccessfully = true,
                        apiKeys = state.apiKeys + creationResult.keyInfo
                    )
                    showVaultKind(VaultKind.KEY)
                    // Reload secrets to show the newly created one
                    loadSecrets()
                }?.onFailure { secretException ->
                    // API key created but secret storage failed - still show as partial success
                    state = state.copy(
                        isOperationInProgress = false,
                        apiKeyCreatedSuccessfully = true,
                        apiKeys = state.apiKeys + creationResult.keyInfo,
                        errorMessage = "Publish key created but not stored as a secret: ${secretException.message}"
                    )
                }

                // If secretDataProvider is null, just mark as success
                if (secretDataProvider == null) {
                    state = state.copy(
                        isOperationInProgress = false,
                        apiKeyCreatedSuccessfully = true,
                        apiKeys = state.apiKeys + creationResult.keyInfo
                    )
                }
            }.onFailure { exception ->
                state = state.copy(
                    isOperationInProgress = false,
                    errorMessage = exception.message ?: "Failed to create the publish key"
                )
            }
        }
    }

    /**
     * Clear the API key created success flag.
     */
    fun clearApiKeyCreatedFlag() {
        state = state.copy(apiKeyCreatedSuccessfully = false)
    }

    /**
     * Revoke an API key.
     */
    fun revokeApiKey(keyId: String) {
        if (pluginStoreApiKeyProvider == null) return

        state = state.copy(isOperationInProgress = true)

        scope.launch {
            val result = pluginStoreApiKeyProvider.revokeApiKey(keyId)

            result.onSuccess {
                state = state.copy(
                    isOperationInProgress = false,
                    apiKeys = state.apiKeys.filter { it.id != keyId }
                )
            }.onFailure { exception ->
                state = state.copy(
                    isOperationInProgress = false,
                    errorMessage = exception.message ?: "Failed to revoke the publish key"
                )
            }
        }
    }

    /**
     * Show the API Keys list dialog.
     */
    fun showApiKeysListDialog() {
        state = state.copy(showApiKeysListDialog = true)
        loadApiKeys()
    }

    /**
     * Hide the API Keys list dialog.
     */
    fun hideApiKeysListDialog() {
        state = state.copy(showApiKeysListDialog = false)
    }
}

/**
 * State for Secret Manager panel - matches bundled plugin state
 */
data class SecretManagerState(
    val secrets: List<SecretEntryData> = emptyList(),
    /** Per-row server authorization, separated from the binary-stable secret value object. */
    val secretAccess: Map<String, SecretAccessState> = emptyMap(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isOperationInProgress: Boolean = false,
    val errorMessage: String? = null,
    /** A share-dialog failure, shown inside the dialog (the panel error renders behind it). */
    val shareDialogError: String? = null,
    val shareRolesError: String? = null,
    val searchQuery: String = "",
    val showCreateDialog: Boolean = false,
    val showEditDialog: Boolean = false,
    val showDeleteDialog: Boolean = false,
    val selectedSecret: SecretEntryData? = null,
    val expandedSecretIds: Set<String> = emptySet(),
    val visiblePasswordIds: Set<String> = emptySet(),
    val pageSize: Int = 50,
    val currentOffset: Int = 0,
    val hasMore: Boolean = true,
    val lastLoadDurationMs: Long? = null,
    /** Local vault-health report from the last check, or null if none has run. */
    val healthReport: VaultHealth.Report? = null,
    val isCheckingHealth: Boolean = false,
    val healthError: String? = null,
    val showBackupDialog: Boolean = false,
    val isBackupBusy: Boolean = false,
    val backupError: String? = null,
    /** Result line from the last export/restore, or null. */
    val backupStatus: String? = null,
    // Sharing-related state
    val showShareDialog: Boolean = false,
    val secretShares: List<SecretShareData> = emptyList(),
    val secretShareTargets: Map<String, SecretShareTargetState> = emptyMap(),
    val isLoadingShares: Boolean = false,
    // Available users and roles for sharing
    val availableUsers: List<ShareUserRow> = emptyList(),
    val availableRoles: List<ShareRoleRow> = emptyList(),
    val isLoadingUsers: Boolean = false,
    val isLoadingRoles: Boolean = false,
    /**
     * Whether to offer role targets in the share dialog.
     *
     * A role share fans out to every holder, and `user` is a descendant of every role,
     * so sharing with it publishes the credential to the whole deployment. Until
     * 20260809000000 the only thing preventing that was that non-admins could not open
     * this panel; now that everyone can, the server refuses an ungranted role share and
     * this hides the tab that would produce one. UI convenience, not the enforcement.
     */
    val canShareWithRoles: Boolean = false,
    // Plugin Store API Key management
    val canManageApiKeys: Boolean = false,
    val showCreateApiKeyDialog: Boolean = false,
    val showApiKeysListDialog: Boolean = false,
    val apiKeys: List<ApiKeyInfo> = emptyList(),
    val isLoadingApiKeys: Boolean = false,
    val apiKeyCreatedSuccessfully: Boolean = false, // Flag to show success message
    // AI provider key entry (writes through ProviderCredentialStore, not createSecret,
    // so the entry is tagged and shaped the way the AI Providers panel expects)
    val showAiProviderKeyDialog: Boolean = false,
    val aiProviderKeyProviderId: String = ProviderRegistry.default.id,
    val aiProviderKeyDraft: String = "",
    val canAddAiProviderKey: Boolean = false,
    /** Where each provider's credential currently comes from, for add-vs-change. */
    val aiProviderSources: Map<String, CredentialSource> = emptyMap()
) {
    val shareErrors: String? get() = listOfNotNull(shareDialogError, shareRolesError).distinct().joinToString("\n").ifEmpty { null }

    /** The share dialog's Roles tab: the global permission, or any role the server offered. */
    val showRolesTab: Boolean get() = canShareWithRoles || availableRoles.isNotEmpty()

    /** A role share the dialog may send: any role with the permission, else only an offered one. */
    fun canShareWithRole(roleId: String): Boolean = canShareWithRoles || availableRoles.any { it.id == roleId }
}

/** UI-safe projection of the API access envelope. */
data class SecretAccessState(
    val orgId: String? = null,
    val orgSlug: String? = null,
    val isOrgOwned: Boolean = false,
    val canManage: Boolean = false,
) {
    companion object {
        val READ_ONLY = SecretAccessState()
    }
}

/** Organisation identity carried beside the binary-stable share row. */
data class SecretShareTargetState(
    val orgId: String? = null,
    val orgSlug: String? = null,
)

private fun SecretEntryWithAccessData.toAccessState(): SecretAccessState =
    SecretAccessState(
        orgId = orgId,
        orgSlug = orgSlug,
        isOrgOwned = isOrgOwned,
        canManage = canManage,
    )
