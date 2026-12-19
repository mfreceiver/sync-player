package cn.vectory.syncplayer.security

import androidx.lifecycle.Lifecycle
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AppLockManagerTest {
    private fun manager(preferences: Flow<Boolean>): AppLockManager =
        AppLockManager(mockk<UserPreferencesRepository> { every { secureLockEnabled } returns preferences })

    private fun AppLockManager.start() = onStateChanged(mockk(), Lifecycle.Event.ON_START)
    private fun AppLockManager.stop() = onStateChanged(mockk(), Lifecycle.Event.ON_STOP)

    @Test
    fun `cold start remains gated until async read completes`() = runTest {
        val preferences = MutableStateFlow(false)
        val manager = manager(preferences)
        manager.startPreferenceCollection(backgroundScope)
        manager.start()
        assertEquals(AppLockState.READING, manager.state.value)
        runCurrent()
        assertEquals(AppLockState.UNLOCKED, manager.state.value)
        manager.stop()
        manager.start()
        assertEquals(AppLockState.UNLOCKED, manager.state.value)
    }

    @Test
    fun `warm lock preference is applied on start and stop`() = runTest {
        val preferences = MutableStateFlow(true)
        val manager = manager(preferences)
        manager.startPreferenceCollection(backgroundScope)
        runCurrent()
        manager.start()
        assertEquals(AppLockState.LOCKED, manager.state.value)
        manager.unlock()
        assertEquals(AppLockState.UNLOCKED, manager.state.value)
        manager.stop()
        assertEquals(AppLockState.LOCKED, manager.state.value)
        manager.start()
        assertEquals(AppLockState.LOCKED, manager.state.value)
    }

    @Test
    fun `slow cold read eventually locks without blocking start`() = runTest {
        val manager = manager(flow { awaitCancellation() })
        manager.startPreferenceCollection(backgroundScope)
        manager.start()
        runCurrent()
        advanceTimeBy(1_999L)
        assertEquals(AppLockState.READING, manager.state.value)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(AppLockState.LOCKED, manager.state.value)
    }

    @Test
    fun `transient failure locks then recovers without unlocking an active lock`() = runTest {
        var reads = 0
        val preferences = MutableStateFlow(false)
        val manager = manager(flow {
            if (++reads == 1) throw IOException()
            preferences.collect { emit(it) }
        })
        manager.startPreferenceCollection(backgroundScope)
        manager.start()
        runCurrent()
        assertEquals(AppLockState.LOCKED, manager.state.value)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(AppLockState.LOCKED, manager.state.value)

        manager.unlock()
        manager.stop()
        manager.start()
        assertEquals(AppLockState.UNLOCKED, manager.state.value)
    }

    @Test
    fun `permanent failure stays locked without retrying`() = runTest {
        var reads = 0
        val manager = manager(flow {
            reads++
            throw IllegalStateException()
        })
        manager.startPreferenceCollection(backgroundScope)
        manager.start()
        advanceTimeBy(10_000)
        assertEquals(AppLockState.LOCKED, manager.state.value)
        assertEquals(1, reads)
    }

    @Test
    fun `subscription cancellation bypasses failure and retry`() = runTest {
        var reads = 0
        val manager = manager(flow {
            reads++
            throw CancellationException()
        })
        manager.startPreferenceCollection(backgroundScope)
        manager.start()
        runCurrent()
        assertEquals(AppLockState.READING, manager.state.value)
        advanceTimeBy(10_000)
        assertEquals(1, reads)
        assertEquals(AppLockState.LOCKED, manager.state.value)
    }
}
