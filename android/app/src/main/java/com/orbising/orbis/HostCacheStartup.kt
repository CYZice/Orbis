package com.orbising.orbis

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keep disk reads and initial title capture off the caller while the connection starts. */
internal suspend fun loadHostCache(
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    load: () -> RemoteState,
): RemoteState = withContext(dispatcher) { load().reconcileSessionTitleCache() }
