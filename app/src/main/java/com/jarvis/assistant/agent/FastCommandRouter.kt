package com.jarvis.assistant.agent

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings as AndroidSettings
import android.util.Log
import android.view.KeyEvent
import com.jarvis.assistant.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.memory.MemoryManager
import java.util.Calendar
import java.util.Locale

data class FastCommandResult(
    val handled: Boolean,
    val success: Boolean = true,
    val summary: String = ""
)

/**
 * Deterministic fast-command router.
 * Executes simple phone commands, app launches, system toggles, media keys,
 * navigation, alarms, and calls in < 50ms without invoking the LLM or network.
 */
object FastCommandRouter {

    private const val TAG = "FastCommandRouter"

    fun execute(context: Context, rawTask: String): FastCommandResult {
        val task = rawTask.trim()
        val lower = task.lowercase(Locale.ROOT)
        val memory = MemoryManager.get(context)

        // Check for learned command corrections first
        val corrected = memory.findCorrection(lower)
        val effectiveTask = corrected ?: lower

        // 1. Direct Memory / Personalization Commands
        handleMemoryCommands(context, task, lower, memory)?.let { return it }

        // 2. Flashlight / Torch
        handleFlashlight(context, effectiveTask)?.let { return it }

        // 3. Volume & Audio Controls
        handleVolume(context, effectiveTask)?.let { return it }

        // 4. Media Playback Controls
        handleMedia(context, effectiveTask)?.let { return it }

        // 5. Navigation & Accessibility Keys
        handleNavigation(effectiveTask)?.let { return it }

        // 6. Camera
        handleCamera(context, effectiveTask)?.let { return it }

        // 7. System Settings
        handleSettings(context, effectiveTask)?.let { return it }

        // 8. Alarms & Timers
        handleAlarmsAndTimers(context, effectiveTask)?.let { return it }

        // 9. Phone Calls
        handlePhoneCalls(context, effectiveTask)?.let { return it }

        // 10. Web Search
        handleWebSearch(context, effectiveTask)?.let { return it }

        // 11. Fast App Launching (with Hindi, Hinglish, & alias matching)
        handleAppLaunch(context, effectiveTask, memory)?.let { return it }

        return FastCommandResult(handled = false)
    }

    // ---- 1. Memory Commands ----
    private fun handleMemoryCommands(context: Context, raw: String, lower: String, memory: MemoryManager): FastCommandResult? {
        // "remember that [fact]" / "yaad rakhna ki [fact]"
        val rememberRegex = Regex("""(?i)^(?:(?:souviens-toi|retiens|n['’]oublie\s+pas)\s+(?:que\s+)?)(.+)$""")
        rememberRegex.find(lower)?.let { match ->
            val fact = match.groupValues[1].trim()
            val colonIdx = fact.indexOf("is")
            val (key, value) = if (colonIdx > 0 && colonIdx < fact.length - 3) {
                fact.substring(0, colonIdx).trim() to fact.substring(colonIdx + 2).trim()
            } else {
                "fact" to fact
            }
            memory.saveFact(key, value)
            return FastCommandResult(true, true, "D'accord, je m'en souvienderais")
        }

        // "when I say [X] open [Y]" / "quand je dis [X] ouvre [Y]"
        val aliasRegex1 = Regex("""^quand\s+je\s+dis\s+['"]?([^'"]+)['"]?\s+(?:ouvre|lance)\s+['"]?([^'"]+)['"]?$""")
        // "quand je dis [X] alors ouvre [Y]" (replaces the Hindi verb-final structure)
        val aliasRegex2 = Regex("""^quand\s+je\s+dis\s+['"]?([^'"]+)['"]?\s+alors\s+(?:ouvre|lance)\s+['"]?([^'"]+)['"]?$""")

        val aliasMatch = aliasRegex1.find(lower) ?: aliasRegex2.find(lower)
        if (aliasMatch != null) {
            val trigger = aliasMatch.groupValues[1].trim()
            val target = aliasMatch.groupValues[2].trim()
            memory.saveAlias(trigger, target)
            return FastCommandResult(true, true, "D'accord. Quand tu diras '$trigger', J'ouvrirai '$target'.")
        }

        return null
    }

    // ---- 2. Flashlight ----
    private fun handleFlashlight(context: Context, lower: String): FastCommandResult? {
        val onMatch = Regex("""(?<!\p{L})(?:allume(?:\s+la|\s+le)?\s+(?:lampe(?:\s+torche)?|torche)|(?:lampe(?:\s+torche)?|torche)\s+allum[ée]e?)(?!\p{L})""").containsMatchIn(lower)
        val offMatch = Regex("""(?<!\p{L})(?:[ée]teins(?:\s+la|\s+le)?\s+(?:lampe(?:\s+torche)?|torche)|(?:lampe(?:\s+torche)?|torche)\s+[ée]teinte?)(?!\p{L})""").containsMatchIn(lower)

        if (!onMatch && !offMatch) return null

        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            val cameraId = cm?.cameraIdList?.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm?.cameraIdList?.firstOrNull()

            if (cm != null && cameraId != null) {
                cm.setTorchMode(cameraId, onMatch)
                FastCommandResult(true, true, if (onMatch) "Lampe de poche allumée." else "Lampe de poche éteinte.")
            } else {
                FastCommandResult(true, false, "La lampe de poche n'est pas disponible sur cette appareil.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "toggle flashlight failed", e)
            FastCommandResult(true, false, "Impossible de contrôler la lampe de poche.")
        }
    }

    // ---- 3. Volume ----
    private fun handleVolume(context: Context, lower: String): FastCommandResult? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null

        val isUp = Regex("""(?<!\p{L})(?:augmente\s+le\s+volume|monte\s+le\s+volume|volume\s+plus\s+fort|plus\s+fort)(?!\p{L})""").containsMatchIn(lower)
        val isDown = Regex("""(?<!\p{L})(?:baisse\s+le\s+volume|diminue\s+le\s+volume|volume\s+plus\s+bas|moins\s+fort)(?!\p{L})""").containsMatchIn(lower)
        val isMute = Regex("""(?<!\p{L})(?:mets\s+en\s+sourdine|coupe\s+(?:le\s+)?(?:son|volume)|muet|silence)(?!\p{L})""").containsMatchIn(lower)
        val isUnmute = Regex("""(?<!\p{L})(?:r[ée]active\s+le\s+son|remets\s+le\s+son|enl[èe]ve\s+la\s+sourdine|d[ée]sactive\s+la\s+sourdine)(?!\p{L})""").containsMatchIn(lower)
        val isMax = Regex("""(?<!\p{L})(?:volume\s+(?:max|maximum|à\s+fond|au\s+maximum)|plein\s+volume)(?!\p{L})""").containsMatchIn(lower)

        return when {
            isMax -> {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                FastCommandResult(true, true, "Volume au maximum.")
            }
            isMute -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                FastCommandResult(true, true, "Volume coupé.")
            }
            isUnmute -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                FastCommandResult(true, true, "Volume réactivé.")
            }
            isUp -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                FastCommandResult(true, true, "Volume augmenté.")
            }
            isDown -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                FastCommandResult(true, true, "Volume diminué.")
            }
            else -> null
        }
    }

    // ---- 4. Media Controls ----
    private fun handleMedia(context: Context, lower: String): FastCommandResult? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        
        val isPlay = Regex("""(?<!\p{L})(?:joue\s+(?:la\s+)?musique|reprends\s+(?:la\s+)?musique|lance\s+(?:la\s+)?musique|joue\s+(?:une\s+|la\s+)?chanson)(?!\p{L})""").containsMatchIn(lower)
        val isPause = Regex("""(?<!\p{L})(?:mets\s+(?:la\s+)?musique\s+en\s+pause|pause\s+(?:la\s+)?musique|arr[êe]te\s+(?:la\s+)?musique|stoppe\s+(?:la\s+)?musique)(?!\p{L})""").containsMatchIn(lower)
        val isNext = Regex("""(?<!\p{L})(?:chanson\s+suivante|morceau\s+suivant|piste\s+suivante|passe\s+(?:la\s+)?chanson)(?!\p{L})""").containsMatchIn(lower)
        val isPrev = Regex("""(?<!\p{L})(?:chanson\s+pr[ée]c[ée]dente|morceau\s+pr[ée]c[ée]dent|piste\s+pr[ée]c[ée]dente|chanson\s+d['’]avant)(?!\p{L})""").containsMatchIn(lower)

        return when {
            isPlay -> {
                sendMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY)
                FastCommandResult(true, true, "Musique lancée")
            }
            isPause -> {
                sendMediaKey(am, KeyEvent.KEYCODE_MEDIA_PAUSE)
                FastCommandResult(true, true, "Musique en pause.")
            }
            isNext -> {
                sendMediaKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
                FastCommandResult(true, true, "Prochain son.")
            }
            isPrev -> {
                sendMediaKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                FastCommandResult(true, true, "Son précédent.")
            }
            else -> null
        }
    }

    private fun sendMediaKey(am: AudioManager, keyCode: Int) {
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    // ---- 5. Navigation & Accessibility Keys ----
    private fun handleNavigation(lower: String): FastCommandResult? {
        val a11y = JarvisAccessibilityService.instance ?: return null

        val isBack = Regex("""(?<!\p{L})(?:retour|reviens\s+en\s+arri[èe]re|va\s+en\s+arri[èe]re|revenir\s+en\s+arri[èe]re)(?!\p{L})""").containsMatchIn(lower) || lower == "retour"
        val isHome = Regex("""(?<!\p{L})(?:accueil|[ée]cran\s+d['’]accueil|va\s+[àa]\s+l['’]accueil|retour\s+[àa]\s+l['’]accueil)(?!\p{L})""").containsMatchIn(lower) || lower == "accueil"
        val isRecents = Regex("""(?<!\p{L})(?:applications\s+r[ée]centes|apps\s+r[ée]centes|ouvre\s+les\s+r[ée]cents|r[ée]cents)(?!\p{L})""").containsMatchIn(lower)
        val isNotifs = Regex("""(?<!\p{L})(?:notifications|ouvre\s+les\s+notifications|panneau\s+des\s+notifications|affiche\s+les\s+notifications)(?!\p{L})""").containsMatchIn(lower)
        val isQuickSettings = Regex("""(?<!\p{L})(?:param[èe]tres\s+rapides|ouvre\s+les\s+param[èe]tres\s+rapides)(?!\p{L})""").containsMatchIn(lower)
        val isScrollDown = Regex("""(?<!\p{L})(?:fais\s+d[ée]filer\s+vers\s+le\s+bas|d[ée]file\s+vers\s+le\s+bas|descends|scroll\s+vers\s+le\s+bas)(?!\p{L})""").containsMatchIn(lower)
        val isScrollUp = Regex("""(?<!\p{L})(?:fais\s+d[ée]filer\s+vers\s+le\s+haut|d[ée]file\s+vers\s+le\s+haut|remonte|scroll\s+vers\s+le\s+haut)(?!\p{L})""").containsMatchIn(lower)
        val isScreenshot = Regex("""(?<!\p{L})(?:capture\s+d['’][ée]cran|fais\s+une\s+capture(?:\s+d['’][ée]cran)?|prends\s+une\s+capture(?:\s+d['’][ée]cran)?|screenshot)(?!\p{L})""").containsMatchIn(lower)

        return when {
            isBack -> {
                a11y.pressKey("back")
                FastCommandResult(true, true, "Retour.")
            }
            isHome -> {
                a11y.pressKey("home")
                FastCommandResult(true, true, "Retour à l'accueil.")
            }
            isRecents -> {
                a11y.pressKey("recents")
                FastCommandResult(true, true, "Affichage des applications récentes")
            }
            isNotifs -> {
                a11y.pressKey("notifications")
                FastCommandResult(true, true, "Ouverture des notifications")
            }
            isQuickSettings -> {
                a11y.pressKey("quick_settings")
                FastCommandResult(true, true, "Ouverture des réglages rapides.")
            }
            isScrollDown -> {
                a11y.scroll(null, "down")
                FastCommandResult(true, true, "Défillement vers le bas")
            }
            isScrollUp -> {
                a11y.scroll(null, "up")
                FastCommandResult(true, true, "Défillement vers le haut.")
            }
            isScreenshot -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val ok = a11y.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                    FastCommandResult(true, ok, if (ok) "Capture d'écran éffectuée." else "Impossible de capturer l'écran")
                } else {
                    FastCommandResult(true, false, "Screenshot requires Android 11 or higher.")
                }
            }
            else -> null
        }
    }

    // ---- 6. Camera ----
    private fun handleCamera(context: Context, lower: String): FastCommandResult? {
        val isCamera = Regex("""(?<!\p{L})(?:ouvre\s+(?:l['’]appareil\s+photo|la\s+cam[ée]ra)|lance\s+(?:l['’]appareil\s+photo|la\s+cam[ée]ra)|prends\s+une\s+photo|prendre\s+une\s+photo)(?!\p{L})""").containsMatchIn(lower)
        if (!isCamera) return null

        return try {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            FastCommandResult(true, true, "Ouverture de la camera")
        } catch (e: Exception) {
            Log.e(TAG, "open camera failed", e)
            FastCommandResult(true, false, "Impossible d'ouvrir la camera.")
        }
    }

    // ---- 7. System Settings ----
    private fun handleSettings(context: Context, lower: String): FastCommandResult? {
        val isWifi = Regex("""(?<!\p{L})(?:ouvre\s+les\s+param[èe]tres\s+wi-?fi|param[èe]tres\s+wi-?fi)(?!\p{L})""").containsMatchIn(lower)
        val isBt = Regex("""(?<!\p{L})(?:ouvre\s+les\s+param[èe]tres\s+bluetooth|param[èe]tres\s+bluetooth)(?!\p{L})""").containsMatchIn(lower)
        val isGeneralSettings = Regex("""(?<!\p{L})(?:ouvre\s+les\s+param[èe]tres|ouvre\s+les\s+r[ée]glages|param[èe]tres)(?!\p{L})""").containsMatchIn(lower)
        return when {
            isWifi -> {
                val intent = Intent(AndroidSettings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                FastCommandResult(true, true, "Ouverture des paramètres Wi-Fi.")
            }
            isBt -> {
                val intent = Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                FastCommandResult(true, true, "Ouverture des paramètres Bluetooth.")
            }
            isGeneralSettings -> {
                val intent = Intent(AndroidSettings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                FastCommandResult(true, true, "OOuverture des paramètres.")
            }
            else -> null
        }
    }

    // ---- 8. Alarms & Timers ----
    private fun handleAlarmsAndTimers(context: Context, lower: String): FastCommandResult? {
        // Alarms: "set alarm for 7:30 am", "set alarm for 6 am", "alarm lagao 7 baje"
        val alarmRegex = Regex("""(?:mets\s+un\s+r[ée]veil\s+[àa]|r[èe]gle\s+un\s+r[ée]veil\s+[àa]|r[ée]veille-moi\s+[àa]|alarme\s+[àa])\s+(\d{1,2})(?:\s*(?:h|heures?|:)\s*(\d{2})?)?\s*(du\s+matin|du\s+soir|de\s+l['’]apr[èe]s-midi)?""")
        alarmRegex.find(lower)?.let { match ->
            var hour = match.groupValues[1].toIntOrNull() ?: return@let
            val minute = match.groupValues[2].toIntOrNull() ?: 0
            val ampm = match.groupValues[3].lowercase()

            if (ampm == "pm" && hour < 12) hour += 12
            if (ampm == "am" && hour == 12) hour = 0

            return try {
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis Alarm")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                val displayTime = String.format(Locale.getDefault(), "%02d:%02d", hour, minute)
                FastCommandResult(true, true, "Alarme définie pour $displayTime.")
            } catch (e: Exception) {
                FastCommandResult(true, false, "Impossible de définir une alarme.")
            }
        }

        // Timers: "set timer for 10 minutes", "timer lagao 5 minute"
        val timerRegex = Regex("""(?:mets\s+(?:un\s+)?minuteur\s+(?:de|pour)|lance\s+(?:un\s+)?minuteur\s+(?:de|pour))\s+(\d+)\s*(?:minutes?|min)(?!\p{L})""")
        timerRegex.find(lower)?.let { match ->
            val minutes = match.groupValues[1].toIntOrNull() ?: return@let
            return try {
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, minutes * 60)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis Timer")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                FastCommandResult(true, true, "Minuteur de $minutes minutes démarré.")
            } catch (e: Exception) {
                FastCommandResult(true, false, "Impossible de lancer le minuteur.")
            }
        }

        return null
    }

    // ---- 9. Phone Calls ----
    private fun handlePhoneCalls(context: Context, lower: String): FastCommandResult? {
        val callRegex = Regex("""^(?:appelle|passe\s+un\s+appel\s+[àa]|t[ée]l[ée]phone\s+[àa])\s+(.+)$""")
        val match = callRegex.find(lower) ?: return null
        val target = match.groupValues[1].replace(Regex("""(?<!\p{L})(?:s['’]il\s+te\s+pla[iî]t|svp|stp)(?!\p{L})"""), "").trim()
        if (target.isEmpty()) return null

        // Check if digits
        val isDigits = target.all { it.isDigit() || it == '+' || it == ' ' || it == '-' }
        return if (isDigits) {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${target.filter { it.isDigit() || it == '+' }}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            FastCommandResult(true, true, "Composition du numéro $target.")
        } else {
            // Attempt to look up contact by name
            val number = lookupContactNumber(context, target)
            if (number != null) {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("Numéro:$number")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                FastCommandResult(true, true, "Appel $target.")
            } else {
                val intent = Intent(Intent.ACTION_DIAL).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(intent)
                FastCommandResult(true, true, "Ouverture l'application téléphone pour $target.")
            }
        }
    }

    private fun lookupContactNumber(context: Context, name: String): String? {
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(name))
            val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    // ---- 10. Web Search ----
    private fun handleWebSearch(context: Context, lower: String): FastCommandResult? {
        val searchRegex = Regex("""^(?:recherche(?:\s+sur\s+duckduckgo)?|cherche(?:\s+sur\s+duckduckgo)?|duckduckgo\s+(?:recherche|cherche))\s+(.+)$""")
        val match = searchRegex.find(lower) ?: return null
        val query = match.groupValues[1].replace(Regex("""\b(on\s+google|ko)\b"""), "").trim()
        if (query.isEmpty()) return null

        return try {
            val intent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                putExtra(SearchManager.QUERY, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            FastCommandResult(true, true, "Recherche duckduckgo pour $query.")
        } catch (e: Exception) {
            FastCommandResult(true, false, "Impossible de rechercher sur internet.")
        }
    }

    // ---- 11. Fast App Launching ----
    private fun handleAppLaunch(context: Context, lower: String, memory: MemoryManager): FastCommandResult? {
        val trimmed = lower.replace(Regex("""^(?:peux-tu\s+|pourrais-tu\s+|s['’]il\s+te\s+pla[iî]t\s+|juste\s+)+"""), "").trim()

        // App launch pattern detection (French)
        val patterns = listOf(
            Regex("""^(?:ouvre|lance|d[ée]marre|va\s+sur)\s+(?:l['’]|la\s+|le\s+)?(.+?)(?:\s+appli(?:cation)?)?$"""),
            Regex("""^(.+?)\s+(?:ouvre|lance|d[ée]marre)$"""),
            Regex("""^(?:ouvre|lance)\s+(.+)$""")
)

        var appQuery: String? = null
        for (pattern in patterns) {
            val m = pattern.find(trimmed)
            if (m != null) {
                appQuery = m.groupValues[1].trim()
                break
            }
        }

        // If no explicit prefix/suffix, also check if the whole input is a known app or alias (e.g. "YouTube", "WhatsApp", "YT")
        if (appQuery.isNullOrBlank()) {
            if (trimmed.split(Regex("\\s+")).size <= 2 && trimmed.isNotEmpty()) {
                appQuery = trimmed
            } else {
                return null
            }
        }

        val normalized = normalizeAppName(appQuery)
        val resolvedName = memory.resolveAppAlias(normalized)
        val q = resolvedName.lowercase(Locale.ROOT)

        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }

        val match = apps.firstOrNull { it.first.lowercase(Locale.ROOT) == q || it.second.lowercase(Locale.ROOT) == q }
            ?: apps.firstOrNull { it.first.lowercase(Locale.ROOT).startsWith(q) }
            ?: apps.firstOrNull { it.first.lowercase(Locale.ROOT).contains(q) || q.contains(it.first.lowercase(Locale.ROOT)) }

        if (match != null) {
            val intent = pm.getLaunchIntentForPackage(match.second)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(intent)
                return FastCommandResult(true, true, "Opening ${match.first}.")
            }
        }

        // Known well-known package fallback in case app label is localized in device language (e.g. Hindi)
        val wellKnownPackage = when (q) {
            "youtube" -> "com.google.android.youtube"
            "whatsapp" -> "com.whatsapp"
            "instagram" -> "com.instagram.android"
            "brave" -> "com.brave.browser"
            "thunderbird" -> "net.thunderbird.android"
            "maps", "organic maps" -> "app.organicmaps"
            "play store" -> "com.android.vending"
            "spotify" -> "com.spotify.music"
            "snapchat","snap" -> "com.snapchat.android"
            else -> null
        }

        if (wellKnownPackage != null) {
            val intent = pm.getLaunchIntentForPackage(wellKnownPackage)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(intent)
                val label = q.replaceFirstChar { it.uppercase() }
                return FastCommandResult(true, true, "ouverture de $label.")
            }

            // The command was understood, but the target app is unavailable.
            val label = q.replaceFirstChar { it.uppercase() }
            return FastCommandResult(true, false, "$label n'est pas installé ou ne peut pas être lancé.")
        }

        return null
    }

    private fun normalizeAppName(name: String): String {
        val clean = name.lowercase().trim()
        return when (clean) {
            "yt", "you tube", "utube" -> "youtube"
            "insta", "insta gram" -> "instagram"
            "wp", "whats app", "what's app", "watssap", "watsap" -> "whatsapp"
            "fb" -> "facebook"
            "mail" -> "thunderbird"
            "photo", "photos" -> "gallery"
            "message", "messages", "sms" -> "messages"
            "calc" -> "calculator"
            else -> clean
        }
    }
}
