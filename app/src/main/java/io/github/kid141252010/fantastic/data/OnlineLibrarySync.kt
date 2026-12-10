package io.github.kid141252010.fantastic.data

import android.os.SystemClock
import io.github.kid141252010.fantastic.FantasticApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Process-owned, foreground-only read refresh. No worker is allowed to initiate cloud writes. */
internal class OnlineLibrarySync(private val app: FantasticApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val jobs = mutableMapOf<Source, Job>()
    private val attempts = mutableMapOf<Source, Long>()
    private val identities = mutableMapOf<Source, OnlineAccountKey?>()
    private var started = false
    @Volatile private var foreground = false
    private var appleLease = false

    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            combine(app.appleRuntime.state, app.providerAccounts.summaries, app.onlineLibraryStore.snapshot) { _, _, disk -> disk }
                .collect { disk ->
                    updateAppleLease(disk)
                    for (source in Source.entries) {
                        val adapter = app.onlineLibraryAdapter(source)
                        val account = adapter.currentAccount()
                        val previous = identities[source]
                        if (previous != account) {
                            gate.withLock { jobs.remove(source)?.cancel(); attempts.remove(source) }
                            identities[source] = account
                        }
                        if (account == null) continue
                        val stored = disk.accounts.firstOrNull { it.account.sameAccount(account) }
                        if (stored == null) {
                            if (foreground && !disk.storageError) {
                                try {
                                    app.onlineLibraryStore.activateDefault(account) { adapter.currentAccount() == account }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { continue }
                            }
                            continue
                        }
                        if (stored.account != account) {
                            try {
                                if (adapter.currentAccount() == account) app.onlineLibraryStore.activate(account,
                                    stored.policy.copy(account = account))
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { continue }
                        }
                        if (foreground && stored.policy.enabled) launchRefresh(source, force = false)
                    }
                }
        }
    }

    fun foregroundChanged(value: Boolean) {
        foreground = value
        start()
        if (!value) updateAppleLease(app.onlineLibraryStore.snapshot.value)
        scope.launch {
            if (value) {
                updateAppleLease(app.onlineLibraryStore.loadedSnapshot())
                Source.entries.forEach { source ->
                    val adapter = app.onlineLibraryAdapter(source)
                    val account = adapter.currentAccount() ?: return@forEach
                    try {
                        app.onlineLibraryStore.activateDefault(account) { adapter.currentAccount() == account }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { return@forEach }
                    launchRefresh(source, force = false)
                }
            }
            else gate.withLock {
                if (!foreground) {
                    jobs.values.forEach { it.cancel() }
                    jobs.clear()
                }
            }
        }
    }

    @Synchronized
    private fun updateAppleLease(disk: OnlineLibraryDiskSnapshot) {
        val active = foreground && disk.accounts.any { it.account.source == Source.Apple && it.policy.enabled }
        if (active == appleLease) return
        appleLease = active
        if (active) app.appleRuntime.retainLease("online-library-foreground")
        else app.appleRuntime.releaseLease("online-library-foreground")
    }

    fun refresh(source: Source) {
        val expected = app.onlineLibraryAdapter(source).currentAccount() ?: return
        refresh(expected)
    }

    fun refresh(account: OnlineAccountKey) {
        start()
        scope.launch { launchRefresh(account.source, force = true, expected = account) }
    }

    fun configure(source: Source, selected: OnlineSyncScope, enabled: Boolean = true) {
        start()
        val expected = app.onlineLibraryAdapter(source).currentAccount() ?: return
        require(selected.type == OnlineSyncScopeType.All || selected.type == OnlineSyncScopeType.Favorites || selected.ids.isNotEmpty())
        scope.launch {
            val oldJob = gate.withLock { jobs.remove(source) }
            oldJob?.cancelAndJoin()
            val adapter = app.onlineLibraryAdapter(source)
            if (adapter.currentAccount() != expected) return@launch
            try {
                val old = app.onlineLibraryStore.loadedSnapshot().accounts.firstOrNull { it.account.sameAccount(expected) }
                val policy = OnlineSyncPolicy(expected, selected, (old?.policy?.revision ?: 0) + 1, enabled)
                app.onlineLibraryStore.activate(expected, policy)
                if (enabled) launchRefresh(source, force = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                app.onlineLibraryStore.markFailed(expected, OnlineSyncStatus.Failed,
                    onlineLibraryDiagnostic(error, OnlineLibraryStage.Storage))
            }
        }
    }

    private suspend fun launchRefresh(source: Source, force: Boolean, expected: OnlineAccountKey? = null) {
        val adapter = app.onlineLibraryAdapter(source)
        val account = adapter.currentAccount() ?: return
        if (expected != null && account != expected) return
        gate.withLock {
            if (!foreground || adapter.currentAccount() != account) return
            val existing = jobs[source]
            if (existing?.isActive == true) {
                if (!force) return
                existing.cancelAndJoin()
            }
            if (!foreground || adapter.currentAccount() != account) return
            val stored = app.onlineLibraryStore.account(account) ?: return
            if (!stored.policy.enabled) return
            val now = SystemClock.elapsedRealtime()
            val previous = attempts[source]
            if (!force && previous != null && now - previous < REFRESH_COOLDOWN_MS) return
            attempts[source] = now
            jobs[source] = scope.launch {
                app.librarySyncCoordinator.sync(adapter, stored.policy)
            }
        }
    }

    private companion object { const val REFRESH_COOLDOWN_MS = 5L * 60 * 1000 }
}
