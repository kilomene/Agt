package com.novainc.agt.legs

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.google.gson.JsonObject
import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.core.AgtSettings
import com.novainc.agt.core.AgtService
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.AlertNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Real Firebase Cloud Messaging: the push leg of AGT.
 *
 * The app is registered in Firebase project agentlink-84609 (Android app
 * com.novainc.agt). Phoenix sends high priority FCM messages from
 * the Phoenix side sender credential (FCM HTTP v1), which never
 * ships in the app and is never entered on the phone. Two payload shapes:
 *
 * 1. Notification plus data {type: "alert", title, message}: lands as a
 *    high importance phone notification through AlertNotifier, even when
 *    the app process was dead: FCM wakes it to deliver here.
 * 2. Data only {type: "wake"}: silently starts the foreground host
 *    service so the job engine polls the desk at once instead of waiting
 *    for the next cycle.
 * 3. Data only {type: "firebase_key", token, ts, sig}: the Firebase
 *    own road. Phoenix mints the custom token and pushes it straight
 *    through FCM, signed with the main key over purpose, token and
 *    timestamp. The phone verifies the main signature and a five
 *    minute freshness window before storing, so renewal never waits
 *    on desk job polling. The signed job kind stays as fallback.
 *
 * Token lifecycle: onNewToken stores the registration token in settings;
 * it rides every desk host heartbeat inside telemetry (fcmToken),
 * which is the address Phoenix pushes to. Nothing about the token is a
 * secret: it is a device address, scoped to this app and project.
 */
class AgtMessagingService : FirebaseMessagingService() {

    private val svcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val store = AgtStore(applicationContext)
        if (store.loadSettings().fcmToken == token) return
        store.updateSettings { s -> if (s.fcmToken == token) s else s.copy(fcmToken = token) }
        // Publish the new address at once instead of waiting for
        // the next heartbeat: ask the running runtime for a desk
        // sync now, which upserts the host row with the fresh
        // telemetry (the token included). When no runtime is up
        // there is nothing to publish through yet: the token is
        // stored above, and the first sync after the service
        // starts carries it.
        svcScope.launch {
            try {
                com.novainc.agt.core.AgtRuntime.peek()?.syncNow()
            } catch (e: Exception) {
                // The regular heartbeat carries the token as soon
                // as the desk is live.
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        if (data["type"] == "firebase_key" && message.notification == null) {
            val store = AgtStore(applicationContext)
            val accepted = FirebaseKeyPush.accept(
                data, store.loadSettings(), System.currentTimeMillis() / 1000
            )
            if (accepted != null) {
                store.updateSettings { s -> s.copy(firebaseToken = accepted) }
                AgtService.startIfDesired(applicationContext)
                svcScope.launch {
                    try {
                        com.novainc.agt.core.AgtRuntime.peek()?.firebase?.refreshNow()
                    } catch (e: Exception) {
                        // The leg reads the stored key on its next cycle.
                    }
                }
            }
            return
        }
        if (data["type"] == "wake" && message.notification == null) {
            // Silent wake: bring the host service up now.
            AgtService.startIfDesired(applicationContext)
            return
        }
        val (title, body) = FcmPayload.resolve(
            data, message.notification?.title, message.notification?.body
        )
        AlertNotifier.notify(applicationContext, title, body, data["kind"] ?: "alert")
        if (data["type"] == "wake") {
            AgtService.startIfDesired(applicationContext)
        }
    }
}

/** Pure payload resolution, unit tested: notification fields win, then
 * data fields, then plain defaults. A malformed push must still land as
 * a readable notification, never a crash. */
object FcmPayload {
    fun resolve(
        data: Map<String, String>,
        notifTitle: String?,
        notifBody: String?
    ): Pair<String, String> {
        val title = notifTitle?.takeIf { it.isNotBlank() }
            ?: data["title"]?.takeIf { it.isNotBlank() }
            ?: "AGT alert"
        val body = notifBody?.takeIf { it.isNotBlank() }
            ?: data["message"]?.takeIf { it.isNotBlank() }
            ?: data["body"]?.takeIf { it.isNotBlank() }
            ?: ""
        return title to body
    }
}

/** Pure acceptance gate for the Firebase own road push, unit tested.
 * Returns the token only when the shape is exact, the timestamp sits
 * inside a five minute window either way, and the main key signature
 * verifies over the canonical purpose token timestamp object. Any
 * doubt returns null and nothing is stored. */
object FirebaseKeyPush {
    fun accept(data: Map<String, String>, settings: AgtSettings, nowSec: Long): String? {
        if (data["type"] != "firebase_key") return null
        val token = data["token"]?.takeIf { it.isNotBlank() } ?: return null
        val ts = data["ts"]?.toLongOrNull() ?: return null
        if (kotlin.math.abs(nowSec - ts) > 300) return null
        val sig = data["sig"]?.takeIf { it.isNotBlank() } ?: return null
        val signed = JsonObject().apply {
            addProperty("purpose", "firebase_key")
            addProperty("token", token)
            addProperty("ts", ts)
        }
        return if (AgentTrust.verifyMainOnly(settings, signed, sig)) token else null
    }
}
