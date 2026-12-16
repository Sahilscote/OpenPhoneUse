package com.phoneuse.app

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import com.phoneuse.agent.GlobalAction
import com.phoneuse.service.FloatingBallController
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Zero-LLM fast-path router: executes common app launches, system settings, navigation,
 * volume controls, and floating-ball commands in ~150ms with 0 API quota usage.
 */
object LocalFastPath {

    private val mainHandler = Handler(Looper.getMainLooper())

    fun tryHandle(context: Context, rawText: String, source: Source): Boolean {
        if (source == Source.CARD || source == Source.ROUTINE) return false
        val text = rawText.trim().lowercase().removeSuffix(".").removeSuffix("!").trim()
        if (text.isEmpty()) return false

        // 1. Floating ball controls via voice
        when {
            text in CLOSE_BALL_PHRASES -> {
                FloatingBallController.setEnabled(false)
                notify(context, "Floating ball hidden")
                return true
            }
            text in SHOW_BALL_PHRASES -> {
                FloatingBallController.setEnabled(true)
                notify(context, "Floating ball active")
                return true
            }
            text in PAUSE_WAKE_PHRASES -> {
                FloatingBallController.setWakeWordEnabled(false)
                notify(context, "Nova voice wake paused (tap ball anytime)")
                return true
            }
            text in RESUME_WAKE_PHRASES -> {
                FloatingBallController.setWakeWordEnabled(true)
                notify(context, "Hello Nova wake-word active")
                return true
            }
        }

        val service = PhoneUseAccessibilityService.instance

        // 2. Instant global navigation (0 API calls)
        when (text) {
            "go back", "back", "peeche jao", "wapas jao" -> {
                if (service != null) {
                    CoroutineScope(Dispatchers.Main).launch { service.controller.globalAction(GlobalAction.BACK) }
                    return true
                }
            }
            "go home", "home", "home screen", "home par jao" -> {
                if (service != null) {
                    CoroutineScope(Dispatchers.Main).launch { service.controller.globalAction(GlobalAction.HOME) }
                    return true
                }
            }
            "recents", "recent apps", "open recents" -> {
                if (service != null) {
                    CoroutineScope(Dispatchers.Main).launch { service.controller.globalAction(GlobalAction.RECENTS) }
                    return true
                }
            }
            "notifications", "open notifications", "notification panel" -> {
                if (service != null) {
                    CoroutineScope(Dispatchers.Main).launch { service.controller.globalAction(GlobalAction.NOTIFICATIONS) }
                    return true
                }
            }
            "quick settings", "control center" -> {
                if (service != null) {
                    CoroutineScope(Dispatchers.Main).launch { service.controller.globalAction(GlobalAction.QUICK_SETTINGS) }
                    return true
                }
            }
        }

        // 3. Instant volume control
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audio != null) {
            when (text) {
                "volume up", "increase volume", "awaaz badhao" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    return true
                }
                "volume down", "decrease volume", "awaaz kam karo" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    return true
                }
                "mute", "mute volume", "silent" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    return true
                }
                "unmute", "unmute volume" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                    return true
                }
            }
        }

        // 4. Direct System Settings shortcuts
        val settingsAction = matchSettingsAction(text)
        if (settingsAction != null) {
            return launchIntent(context, Intent(settingsAction))
        }

        // 5. Direct dialer for raw phone numbers ("call 9876543210")
        val callMatch = CALL_NUMBER_REGEX.matchEntire(text)
        if (callMatch != null) {
            val number = callMatch.groupValues[1].replace(" ", "")
            val dial = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
            return launchIntent(context, dial)
        }

        // 6. Pure single-app launch ("open youtube", "launch whatsapp", "chrome kholo")
        val appQuery = extractPureAppLaunch(text)
        if (appQuery != null) {
            val pkg = resolvePackage(context, appQuery)
            if (pkg != null) {
                val launch = context.packageManager.getLaunchIntentForPackage(pkg)
                if (launch != null && launchIntent(context, launch)) {
                    return true
                }
            }
        }

        return false
    }

    private fun extractPureAppLaunch(text: String): String? {
        // Skip multi-step commands like "open youtube and search..." or "open whatsapp and send..."
        if (MULTI_STEP_WORDS.any { text.contains(" $it ") }) return null
        val prefixMatch = OPEN_PREFIX_REGEX.matchEntire(text)
        if (prefixMatch != null) return prefixMatch.groupValues[2].trim()
        val suffixMatch = OPEN_SUFFIX_REGEX.matchEntire(text)
        if (suffixMatch != null) return suffixMatch.groupValues[1].trim()
        return null
    }

    private fun resolvePackage(context: Context, query: String): String? {
        COMMON_APPS[query]?.let { pkg ->
            if (context.packageManager.getLaunchIntentForPackage(pkg) != null) return pkg
        }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        var partialMatch: String? = null
        for (info in apps) {
            val label = info.loadLabel(pm).toString().trim().lowercase()
            val pkg = info.activityInfo.packageName
            if (label == query) return pkg
            if (partialMatch == null && label.contains(query)) {
                partialMatch = pkg
            }
        }
        return partialMatch
    }

    private fun matchSettingsAction(text: String): String? = when (text) {
        "wifi", "open wifi", "wifi settings", "turn on wifi", "turn off wifi" -> Settings.ACTION_WIFI_SETTINGS
        "bluetooth", "open bluetooth", "bluetooth settings", "turn on bluetooth", "turn off bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
        "settings", "open settings" -> Settings.ACTION_SETTINGS
        "display settings", "brightness settings" -> Settings.ACTION_DISPLAY_SETTINGS
        "sound settings" -> Settings.ACTION_SOUND_SETTINGS
        "battery", "battery settings" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
        "location", "location settings", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
        "airplane mode", "flight mode" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
        "mobile data", "data settings", "internet settings" -> Settings.ACTION_WIRELESS_SETTINGS
        else -> null
    }

    private fun launchIntent(context: Context, intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    private fun notify(context: Context, msg: String) {
        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
    }

    private val CLOSE_BALL_PHRASES = setOf(
        "close floating ball", "hide floating ball", "remove floating ball",
        "close ball", "hide ball", "nova hide", "floating ball band karo", "ball hatao",
    )
    private val SHOW_BALL_PHRASES = setOf(
        "show floating ball", "open floating ball", "floating ball chalu karo",
    )
    private val PAUSE_WAKE_PHRASES = setOf(
        "stop listening", "go to sleep", "nova sleep", "pause listening", "sunna band karo",
    )
    private val RESUME_WAKE_PHRASES = setOf(
        "start listening", "wake up nova", "nova wake up",
    )
    private val MULTI_STEP_WORDS = listOf("and", "aur", "then", "search", "send", "play", "message", "msg", "to", "par", "pe", "mein", "me")
    private val OPEN_PREFIX_REGEX = Regex("""^(open|launch|start|kholo)\s+(.+)$""")
    private val OPEN_SUFFIX_REGEX = Regex("""^(.+?)\s+(kholo|open karo|chalu karo)$""")
    private val CALL_NUMBER_REGEX = Regex("""^(?:call|dial)\s+(\+?[0-9][0-9\s-]{5,15})$""")

    private val COMMON_APPS = mapOf(
        "youtube" to "com.google.android.youtube",
        "yt" to "com.google.android.youtube",
        "whatsapp" to "com.whatsapp",
        "instagram" to "com.instagram.android",
        "insta" to "com.instagram.android",
        "chrome" to "com.android.chrome",
        "browser" to "com.android.chrome",
        "maps" to "com.google.android.apps.maps",
        "google maps" to "com.google.android.apps.maps",
        "gmail" to "com.google.android.gm",
        "play store" to "com.android.vending",
        "spotify" to "com.spotify.music",
        "telegram" to "org.telegram.messenger",
        "facebook" to "com.facebook.katana",
        "fb" to "com.facebook.katana",
        "x" to "com.twitter.android",
        "twitter" to "com.twitter.android",
    )
}
