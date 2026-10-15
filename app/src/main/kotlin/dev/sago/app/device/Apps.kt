package dev.sago.app.device

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings

/** The apps on the phone, found by their spoken names, and opened. */
class Apps(private val context: Context) {

    data class App(val label: String, val component: ComponentName)

    @Volatile private var cache: Pair<Long, List<App>>? = null

    /** Every app with a launcher icon. Labels take ~50 ms to load for 150 apps, so they are kept a minute. */
    fun installed(): List<App> {
        cache?.takeIf { System.currentTimeMillis() - it.first < CACHE_MS }?.let { return it.second }
        val pm = context.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.ResolveInfoFlags.of(0))
            .map { App(it.loadLabel(pm).toString(), ComponentName(it.activityInfo.packageName, it.activityInfo.name)) }
        cache = System.currentTimeMillis() to apps
        return apps
    }

    fun find(name: String): App? = Match.best(name, installed(), threshold = 78) { it.label }

    /** The app with package [pkg], launcher icon or not. */
    fun of(pkg: String): App? = installed().firstOrNull { it.component.packageName == pkg } ?: runCatching {
        val pm = context.packageManager
        App(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(), ComponentName(pkg, ""))
    }.getOrNull()

    /**
     * The home screen app: on it the user is in no app. The default one only: Settings is a home app too
     * (its fallback for when there is none), and "search here" in Settings got "Which app?" on the phone.
     */
    fun launchers(): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pm = context.packageManager
        pm.resolveActivity(home, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            ?.activityInfo?.packageName?.takeIf { it != "android" }?.let { return setOf(it) }
        return pm.queryIntentActivities(home, PackageManager.ResolveInfoFlags.of(0)).mapTo(HashSet()) { it.activityInfo.packageName } - SETTINGS
    }

    /** Opens [app] in a task of its own, or brings it back where the user left it; [fresh]: at its start page. */
    fun launch(app: App, fresh: Boolean = false): Boolean = start(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(app.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (fresh) Intent.FLAG_ACTIVITY_CLEAR_TASK else Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
    )

    /** The Settings action for a page of the Settings app: "Wi-Fi settings", "Bluetooth". Null when [name] isn't one. */
    fun settingsPage(name: String): String? {
        val words = Match.words(name)
        val saysSettings = words.lastOrNull()?.startsWith("setting") == true
        val key = words.filterNot { it.startsWith("setting") || it == "page" || it == "menu" || it == "the" || it == "my" }.joinToString(" ")
        if (saysSettings && key.isEmpty()) return Settings.ACTION_SETTINGS
        val page = PAGES.entries.firstOrNull { (k, _) -> k.split('|').any { it == key } }?.value ?: return null
        // "Open Bluetooth" means its settings too; "open display" alone is too vague to guess.
        return if (saysSettings || key in BARE) page else null
    }

    fun openSettings(action: String): Boolean = start(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /**
     * Opens [app] at its search for [query], for the apps that take one. The app does the searching
     * (its own network use, as when the user types it there); Sago sends nothing anywhere.
     */
    fun search(app: App, query: String): Boolean {
        val intent = searchIntent(app.component.packageName, query)
        return intent.resolveActivity(context.packageManager) != null && start(intent)
    }

    /** [app] takes a search from Sago directly; otherwise only its search box on screen will do. */
    fun canSearch(app: App): Boolean = searchIntent(app.component.packageName, "").resolveActivity(context.packageManager) != null

    private fun searchIntent(pkg: String, query: String): Intent = when (pkg) {
        YOUTUBE -> Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, query)
        MAPS -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query))).setPackage(pkg)
        PLAY -> Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=" + Uri.encode(query))).setPackage(pkg)
        SPOTIFY -> Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(query))).setPackage(pkg)
        else -> Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, query)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun start(intent: Intent): Boolean = runCatching { context.startActivity(intent) }
        .onFailure { android.util.Log.w("Sago", "Could not open $intent", it) }
        .isSuccess

    private companion object {
        const val CACHE_MS = 60_000L
        const val YOUTUBE = "com.google.android.youtube"
        const val MAPS = "com.google.android.apps.maps"
        const val PLAY = "com.android.vending"
        const val SPOTIFY = "com.spotify.music"
        const val SETTINGS = "com.android.settings"

        val PAGES = linkedMapOf(
            "wifi|wi fi|wireless|internet|network" to Settings.ACTION_WIFI_SETTINGS,
            "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
            "display|brightness|screen" to Settings.ACTION_DISPLAY_SETTINGS,
            "sound|sounds|volume|ringtone|sound and vibration" to Settings.ACTION_SOUND_SETTINGS,
            "battery" to Intent.ACTION_POWER_USAGE_SUMMARY,
            "location|gps" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
            "apps|app|applications" to Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
            "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            "mobile data|data usage|data" to Settings.ACTION_DATA_USAGE_SETTINGS,
            "date|time|date and time" to Settings.ACTION_DATE_SETTINGS,
            "language|languages" to Settings.ACTION_LOCALE_SETTINGS,
            "keyboard|keyboards" to Settings.ACTION_INPUT_METHOD_SETTINGS,
            "security" to Settings.ACTION_SECURITY_SETTINGS,
            "privacy" to Settings.ACTION_PRIVACY_SETTINGS,
            "developer|developer options" to Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            "nfc" to Settings.ACTION_NFC_SETTINGS,
            "airplane mode|flight mode|aeroplane mode" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
            "notification|notifications" to Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS,
            "assistant|default apps" to Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
        )
        /** Said without "settings", these still mean the settings page. */
        val BARE = setOf("wifi", "wi fi", "bluetooth", "airplane mode", "flight mode", "aeroplane mode", "nfc", "location", "mobile data")
    }
}
