package com.silentpulse.messenger.feature.drivemode

/** Decides which apps' notifications are read aloud. */
internal object ReadableNotifications {
    private val smsApps = setOf("com.google.android.apps.messaging", "com.android.messaging")
    private val messagingApps = setOf(
        "com.whatsapp",
        "com.facebook.orca",
        "org.telegram.messenger",
        "org.thoughtcrime.securesms",
        "com.snapchat.android",
        "com.instagram.android",
        "com.microsoft.teams",
        "com.microsoft.office.outlook",
        "eu.faircode.email", // FairMail
        "com.fsck.k9", // K-9 Mail / Thunderbird
        "com.google.android.gm",
        "ch.protonmail.android",
        "com.tutao.tutanota"
    )

    fun shouldRead(app: String, ownPackage: String, readAll: Boolean, readSms: Boolean): Boolean =
        if (app == ownPackage || app in smsApps) readSms else readAll || app in messagingApps
}
