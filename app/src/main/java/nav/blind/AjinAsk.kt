package nav.blind

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * 问问阿珍的交接。页面只负责相机、麦克风按钮和答案大字。
 * 听用户说话、看画面、念出答案，由豆包接到 [listener]。
 */
object AjinAsk {
    interface Listener {
        /** 新页面会话开始。服务端必须立即作废上一页尚未完成的请求。 */
        fun onPageStarted(pageSessionId: Long) = Unit

        /**
         * 用户点了麦克风。jpeg 是按下时的一帧，可能为空。
         * 调用方把答案念出来，并用 [showAnswer] 把同一句摆上屏幕。
         */
        fun onMic(pageSessionId: Long, jpeg: ByteArray?)

        /** 页面离开前台。服务端应停麦并撤销该页尚未完成的问答。 */
        fun onPagePaused(pageSessionId: Long) = Unit
    }

    @Volatile
    var listener: Listener? = null

    fun showAnswer(pageSessionId: Long, text: String) {
        val active = synchronized(lock) { activePage }
        if (active == null || active.id != pageSessionId) return
        val activity = active.activity.get() ?: return
        activity.runOnUiThread {
            val stillCurrent = synchronized(lock) {
                activePage?.let { it.id == pageSessionId && it.activity.get() === activity } == true
            }
            if (stillCurrent) activity.showAnswer(text)
        }
    }

    internal fun startPage(activity: ChatActivity): Long {
        return synchronized(lock) {
            val id = nextPageId.incrementAndGet()
            activePage = Page(WeakReference(activity), id)
            id
        }
    }

    internal fun pausePage(activity: ChatActivity, pageSessionId: Long) {
        val changed = synchronized(lock) {
            val active = activePage
            if (active == null || active.id != pageSessionId || active.activity.get() !== activity) {
                false
            } else {
                activePage = null
                true
            }
        }
        if (changed) listener?.onPagePaused(pageSessionId)
    }

    internal fun isPageActive(pageSessionId: Long): Boolean {
        return synchronized(lock) {
            activePage?.let { it.id == pageSessionId && it.activity.get() != null } == true
        }
    }

    internal fun detach(activity: ChatActivity) {
        val detachedId = synchronized(lock) {
            val active = activePage
            if (active == null || active.activity.get() !== activity) {
                null
            } else {
                activePage = null
                active.id
            }
        }
        if (detachedId != null) listener?.onPagePaused(detachedId)
    }

    private data class Page(
        val activity: WeakReference<ChatActivity>,
        val id: Long
    )

    private val lock = Any()
    private val nextPageId = AtomicLong()

    @Volatile
    private var activePage: Page? = null
}
