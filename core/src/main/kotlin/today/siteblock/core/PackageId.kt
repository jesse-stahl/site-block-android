package today.siteblock.core

/** Validation of Android application IDs (package names), plus the never-block list. */
object PackageId {

    /** SiteBlock's own application ID. */
    const val SELF = "today.siteblock.android"

    private val pattern = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    /**
     * Apps that must never be blocked: blocking them would lock the user out of the phone or of
     * SiteBlock's own unlock path (settings, launchers, dialers, installers, permission UI).
     */
    val neverBlock: Set<String> = setOf(
        SELF,
        "com.android.settings",
        "com.samsung.accessibility",
        "com.android.systemui",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.emergency",
        "com.android.vpndialogs",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.samsung.android.incallui",
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher3",
    )

    /**
     * On top of [neverBlock], packages nell may never block remotely (add_block or a focus window), because a remote
     * block on them could lock Jesse out of the gate or the phone: the framework, system UI and keyguard, settings,
     * Google Play services, the credential and biometric prompts the gate's PIN step uses, and common launchers. The
     * app also refuses any package installed as a system app, any home screen app and any package it can't see (see
     * ProtectedAppCheck). Local blocks keep only [neverBlock].
     */
    val remoteNeverBlock: Set<String> = neverBlock + setOf(
        "android",
        "com.android.keyguard",
        "com.android.shell",
        "com.android.providers.settings",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.ext.services",
        "com.google.android.ext.shared",
        "com.google.android.setupwizard",
        "com.google.android.launcher",
        "com.miui.home",
        "com.mi.android.globallauncher",
        "net.oneplus.launcher",
        "com.oneplus.launcher",
        "com.oppo.launcher",
        "com.huawei.android.launcher",
        "com.motorola.launcher3",
        "com.sec.android.app.desktoplauncher",
        // Credential, keyguard and biometric prompts (AOSP and OEM).
        "com.android.keychain",
        "com.android.credentialmanager",
        "com.samsung.android.biometrics.app.setting",
        "com.samsung.android.authfw",
        "com.samsung.android.bio.face.service",
        "com.miui.face",
        "com.oneplus.faceunlock",
        "com.motorola.faceunlock",
    )

    /** Package families covered by [remoteNeverBlock] (e.g. com.google.android.gms.persistent). */
    private val remoteNeverBlockFamilies = listOf(
        "com.android.systemui", "com.android.settings", "com.google.android.gms", "com.google.android.gsf", "com.android.providers",
        "com.android.keyguard", "com.samsung.android.biometrics", "com.samsung.android.bio",
    )

    /** Trim and validate; returns the ID unchanged in case (Android IDs are case-sensitive) or null. */
    fun normalize(raw: String): String? {
        val id = raw.trim()
        return if (id.length <= 255 && pattern.matches(id)) id else null
    }

    fun isBlockable(id: String): Boolean = id !in neverBlock

    /** Whether nell may block [id] (stricter than [isBlockable]). */
    fun isRemotelyBlockable(id: String): Boolean =
        isBlockable(id) && id !in remoteNeverBlock && remoteNeverBlockFamilies.none { id.startsWith("$it.") }
}
