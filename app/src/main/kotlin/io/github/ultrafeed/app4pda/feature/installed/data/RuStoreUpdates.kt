package io.github.ultrafeed.app4pda.feature.installed.data

import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import io.github.ultrafeed.app4pda.data.rustore.RuStoreListing
import io.github.ultrafeed.app4pda.data.rustore.RuStoreRepository
import io.github.ultrafeed.app4pda.data.rustore.RuStoreUnavailable
import io.github.ultrafeed.app4pda.feature.installed.InstalledApp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Check versions in batches; only changed or uncached listings need a full document. */
internal suspend fun checkRuStoreVersions(
    requested: List<InstalledApp>,
    repository: RuStoreRepository,
    settings: AppSettings,
    records: InstalledAppsStore,
    onProgress: () -> Unit,
) {
    val epoch = repository.revisions.cacheEpoch()
    for (chunk in requested.chunked(AppPolicy.RUSTORE_BATCH_SIZE)) {
        if (!settings.current.isRuStoreCheckEnabled) return
        val active = records.sources.ruStoreAllowed(chunk)
        if (active.isEmpty()) continue
        val batch = repository.versions(active.map { it.packageName })
        for (app in active) {
            currentCoroutineContext().ensureActive()
            if (
                !settings.current.isRuStoreCheckEnabled ||
                    repository.revisions.cacheEpoch() != epoch
            )
                return
            if (app.packageName in batch.unresolved)
                repository.revisions.publishIfCurrent(epoch) {
                    records.sources.ruStoreUnresolved(app)
                }
            else
                updateRuStorePage(
                    app,
                    batch.found.getValue(app.packageName),
                    repository,
                    records,
                    epoch,
                )
            onProgress()
        }
    }
}

private suspend fun updateRuStorePage(
    app: InstalledApp,
    listing: RuStoreListing,
    repository: RuStoreRepository,
    records: InstalledAppsStore,
    epoch: Long,
) {
    try {
        val info =
            repository.cached(app.packageName)?.takeIf { it.versionCode == listing.versionCode }
                ?: repository.details(app.packageName, refresh = true)
        repository.revisions.publishIfCurrent(epoch) {
            records.sources.applyRuStore(checkNotNull(app.local), info)
        }
    } catch (_: RuStoreUnavailable) {
        repository.revisions.publishIfCurrent(epoch) { records.sources.ruStoreUnavailable(app) }
    }
}
