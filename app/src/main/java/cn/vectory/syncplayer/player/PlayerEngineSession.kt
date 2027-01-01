package cn.vectory.syncplayer.player

/**
 * Identity of one engine prepare attempt. [epoch] is monotonically increasing across every
 * prepare within a [PlayerEngineSession], even when the same media is prepared again.
 */
internal data class EngineBinding(
    val mediaId: Long,
    val epoch: Long,
)

/**
 * Tracks which engine binding is current and allows at most one EndOfMedia acceptance per
 * binding. Stale callbacks carrying an older binding are ignored.
 */
internal class PlayerEngineSession {
    private var nextEpoch = 0L
    private var eofAcceptedEpoch: Long? = null

    var current: EngineBinding? = null
        private set

    fun beginPrepare(mediaId: Long): EngineBinding {
        val epoch = ++nextEpoch
        eofAcceptedEpoch = null
        val binding = EngineBinding(mediaId, epoch)
        current = binding
        return binding
    }

    fun isCurrent(binding: EngineBinding): Boolean = current == binding

    fun tryAcceptEof(binding: EngineBinding): Boolean {
        if (current != binding || eofAcceptedEpoch == binding.epoch) {
            return false
        }
        eofAcceptedEpoch = binding.epoch
        return true
    }

    fun invalidate() {
        current = null
        eofAcceptedEpoch = null
    }
}
