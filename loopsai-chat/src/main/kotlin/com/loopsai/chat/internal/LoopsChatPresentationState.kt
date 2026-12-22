package com.loopsai.chat.internal

internal class LoopsChatPresentationState(
    initialSearchConsumed: Boolean = false
) {
    var loadGeneration: Long = 0L
        private set

    var contentRevealed: Boolean = false
        private set

    var dispatchedEntryAction: Boolean = false
        private set

    var initialSearchConsumed: Boolean = initialSearchConsumed
        private set

    private var loadedInitialSearchInUrl: Boolean = false
    private var currentLoadFailed: Boolean = false

    fun shouldIncludeInitialSearchInUrl(
        initialSearchQuery: String?,
        hasPendingProductQuestion: Boolean = false,
        hasPendingSearch: Boolean = false
    ): Boolean {
        if (initialSearchConsumed || hasPendingProductQuestion || hasPendingSearch) return false
        return !initialSearchQuery.isNullOrBlank()
    }

    fun beginLoad(includesInitialSearchInUrl: Boolean): Long {
        loadGeneration += 1L
        contentRevealed = false
        dispatchedEntryAction = false
        currentLoadFailed = false
        loadedInitialSearchInUrl = includesInitialSearchInUrl
        return loadGeneration
    }

    fun beginWarmResume(): Long {
        loadGeneration += 1L
        contentRevealed = false
        dispatchedEntryAction = false
        currentLoadFailed = false
        loadedInitialSearchInUrl = false
        return loadGeneration
    }

    fun consumeInitialSearchForBridge(initialSearchQuery: String?): String? {
        if (initialSearchConsumed) return null
        val trimmed = initialSearchQuery?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        initialSearchConsumed = true
        dispatchedEntryAction = true
        return trimmed
    }

    fun markEntryActionDispatched() {
        dispatchedEntryAction = true
    }

    fun consumeDispatchedEntryAction(): Boolean {
        val wasDispatched = dispatchedEntryAction
        dispatchedEntryAction = false
        return wasDispatched
    }

    fun markInitialSearchConsumed() {
        initialSearchConsumed = true
        loadedInitialSearchInUrl = false
    }

    fun onLoadSucceeded() {
        if (!currentLoadFailed && loadedInitialSearchInUrl) {
            initialSearchConsumed = true
            loadedInitialSearchInUrl = false
        }
    }

    fun onLoadError() {
        currentLoadFailed = true
        loadedInitialSearchInUrl = false
    }

    fun tryReveal(generation: Long = loadGeneration): Boolean {
        if (generation != loadGeneration || contentRevealed) return false
        contentRevealed = true
        return true
    }

    fun onDestroyView() {
        loadGeneration += 1L
        contentRevealed = false
        dispatchedEntryAction = false
        currentLoadFailed = false
        loadedInitialSearchInUrl = false
    }
}
