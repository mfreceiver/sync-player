package cn.vectory.syncplayer.security

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

enum class AppLockState { READING, LOCKED, UNLOCKED }

@Singleton
class AppLockManager @Inject constructor(
    private val userPrefs: UserPreferencesRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : LifecycleEventObserver {

    private val _state = MutableStateFlow(AppLockState.READING)
    val state: StateFlow<AppLockState> = _state.asStateFlow()

    private val stateLock = Any()
    private var secureLockEnabled: Boolean? = null
    private var checkOnNextStart = true
    private var waitingForPreference = false
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    fun lock() = synchronized(stateLock) {
        waitingForPreference = false
        _state.value = AppLockState.LOCKED
    }

    fun unlock() = synchronized(stateLock) {
        _state.value = AppLockState.UNLOCKED
    }

    fun register() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        startPreferenceCollection(scope)
    }

    internal fun startPreferenceCollection(scope: CoroutineScope) {
        scope.launch {
            userPrefs.secureLockEnabled
                .retryWhen { cause, _ ->
                    if (cause !is Exception || cause is CancellationException) throw cause
                    publishPreference(true)
                    if (cause !is IOException) return@retryWhen false
                    delay(LOCK_PREF_RETRY_BACKOFF_MS)
                    true
                }
                .catch { if (it !is Exception || it is CancellationException) throw it }
                .collect(::publishPreference)
        }
        scope.launch {
            delay(COLD_START_READ_TIMEOUT_MS)
            synchronized(stateLock) {
                if (secureLockEnabled == null) publishPreference(true)
            }
        }
    }

    private fun publishPreference(enabled: Boolean) = synchronized(stateLock) {
        secureLockEnabled = enabled
        if (waitingForPreference) {
            waitingForPreference = false
            _state.value = if (enabled) AppLockState.LOCKED else AppLockState.UNLOCKED
        }
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        synchronized(stateLock) {
            when (event) {
                // ON_PAUSE can come from the biometric prompt itself.
                Lifecycle.Event.ON_STOP -> {
                    checkOnNextStart = true
                    if (secureLockEnabled == true) _state.value = AppLockState.LOCKED
                }
                Lifecycle.Event.ON_START -> {
                    if (!checkOnNextStart) return
                    checkOnNextStart = false
                    when (secureLockEnabled) {
                        true -> _state.value = AppLockState.LOCKED
                        false -> if (_state.value == AppLockState.READING) {
                            _state.value = AppLockState.UNLOCKED
                        }
                        null -> waitingForPreference = _state.value == AppLockState.READING
                    }
                }
                else -> Unit
            }
        }
    }

    companion object {
        private const val LOCK_PREF_RETRY_BACKOFF_MS = 5_000L
        private const val COLD_START_READ_TIMEOUT_MS = 2_000L
    }
}
