package com.sunnytv.app.privacy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony

/** Decides which apps count as chat apps. These never reach the car screen. */
class MessagingApps(context: Context) {

    private val known = setOf(
        "com.whatsapp", "com.whatsapp.w4b",
        "com.google.android.apps.messaging", "com.samsung.android.messaging",
        "com.facebook.orca", "com.facebook.mlite", "com.instagram.android",
        "org.telegram.messenger", "org.thoughtcrime.securesms", "com.snapchat.android",
        "com.discord", "com.viber.voip", "jp.naver.line.android", "com.tencent.mm",
        "com.skype.raider", "com.microsoft.teams", "com.Slack", "com.google.android.gm",
        "com.google.android.apps.dynamite", "com.kakao.talk", "kik.android",
        "com.android.mms", "com.android.messaging",
    )

    private val packages: Set<String> = buildSet {
        addAll(known)
        Telephony.Sms.getDefaultSmsPackage(context)?.let { add(it) }
        // Any app that can open an SMS conversation.
        val sms = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:"))
        @Suppress("DEPRECATION")
        context.packageManager.queryIntentActivities(sms, 0).forEach { add(it.activityInfo.packageName) }
    }

    fun isMessaging(packageName: String?): Boolean = packageName != null && packageName in packages
}
