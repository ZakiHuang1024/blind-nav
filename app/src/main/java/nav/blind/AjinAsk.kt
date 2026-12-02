package nav.blind

import java.lang.ref.WeakReference

/**
 * 问问阿珍的交接。页面只负责相机、麦克风按钮和答案大字。
 * 听用户说话、看画面、念出答案，由豆包接到 [listener]。
 */
object AjinAsk {
    interface Listener {
        /**
         * 用户点了麦克风。jpeg 是按下时的一帧，可能为空。
         * 调用方把答案念出来，并用 [showAnswer] 把同一句摆上屏幕。
         */
        fun onMic(jpeg: ByteArray?)
    }

    var listener: Listener? = null

    fun showAnswer(text: String) {
        page?.get()?.showAnswer(text)
    }

    internal fun attach(activity: ChatActivity) {
        page = WeakReference(activity)
    }

    internal fun detach(activity: ChatActivity) {
        if (page?.get() === activity) page = null
    }

    private var page: WeakReference<ChatActivity>? = null
}
