package dz.lfwto.app

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

// Reception des notifications push (messages de type "data" envoyes par le relais Google Sheet)
class LfwtoMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(m: RemoteMessage) {
        val title = m.data["title"] ?: m.notification?.title ?: "LFWTO"
        val body = m.data["body"] ?: m.notification?.body ?: ""
        val target = m.data["target"] ?: "cloche"
        Notif.incUnread(this)
        Notif.show(this, title, body, target)
    }
}
