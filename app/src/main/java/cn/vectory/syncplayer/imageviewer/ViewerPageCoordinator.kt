package cn.vectory.syncplayer.imageviewer

internal class ViewerPageCoordinator {
    private var nextToken = 0L
    private var activeTransition: PageTransition? = null

    fun requestTurn(window: ViewerWindow, direction: PageDirection): PageTransition? {
        val target = window.slot(direction) ?: return null
        val transition = PageTransition(++nextToken, window.current.key, target.key, window.revision, direction)
        activeTransition = transition
        return transition
    }

    fun complete(
        transition: PageTransition,
        window: ViewerWindow,
        commit: (PageTransition) -> Boolean,
    ): Boolean {
        if (activeTransition != transition) return false
        if (window.revision != transition.queueRevision) return false
        if (window.current.key != transition.source) return false
        if (window.slot(transition.direction)?.key != transition.target) return false

        activeTransition = null
        return commit(transition)
    }

    fun cancel() {
        activeTransition = null
    }
}
