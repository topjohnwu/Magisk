import org.gradle.api.cache.Cleanup

beforeSettings {
    caches {
        cleanup.set(Cleanup.ALWAYS)
        releasedWrappers.setRemoveUnusedEntriesAfterDays(1)
        snapshotWrappers.setRemoveUnusedEntriesAfterDays(1)
        downloadedResources.setRemoveUnusedEntriesAfterDays(1)
        createdResources.setRemoveUnusedEntriesAfterDays(1)
        buildCache.setRemoveUnusedEntriesAfterDays(1)
    }
}
