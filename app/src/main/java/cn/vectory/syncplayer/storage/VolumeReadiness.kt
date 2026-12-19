package cn.vectory.syncplayer.storage

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred

/** First restoration attempt has finished. Individual volumes still require availability checks. */
@Singleton
class VolumeReadiness @Inject constructor() {
    private val firstAttempt = CompletableDeferred<Unit>()

    internal fun finishFirstAttempt() {
        firstAttempt.complete(Unit)
    }

    suspend fun awaitReady() = firstAttempt.await()
}
