package music.tune.android

import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val accessGeneration by lazy {
    AccessCode.generation(BuildConfig.ASIS_ADMIN_VERIFIER, BuildConfig.ASIS_HQ_VERIFIER)
}

private val roleBindings by lazy {
    LocalRole.entries.associateWith { role ->
        val verifier = when (role) {
            LocalRole.ADMIN -> BuildConfig.ASIS_ADMIN_VERIFIER
            LocalRole.HQ -> BuildConfig.ASIS_HQ_VERIFIER
        }
        if (verifier.isBlank() || (role == LocalRole.ADMIN && !ModerationAccess.enabled)) ""
        else digest(accessGeneration + "|" + role.name)
    }
}

private const val GENERATION = "studio.generation"
private const val MODERATION = "studio.moderation."

internal class LocalGrants(private val prefs: android.content.SharedPreferences,
                           private val generation: String = accessGeneration,
                           private val binding: (LocalRole) -> String = { roleBindings.getValue(it) }) {
    private fun key(uid: String, role: LocalRole) = "studio.grant.${digest(uid)}.${role.name}"
    private fun sealedKey(uid: String) = MODERATION + digest(uid)
    fun envelope(uid: String) = prefs.getString(sealedKey(uid), null)

    // Called before loading the profile. Revoke all accounts, including legacy single-role grants.
    fun reconcile(): List<String> {
        if (prefs.getString(GENERATION,null) == generation) return emptyList()
        val stale = mutableListOf<String>()
        val edit = prefs.edit()
        val restricted = setOf(CarDisplay.ENABLED, CarDisplay.SCALE, CarDisplay.TOP, "pureAudio")
        for ((key, value) in prefs.all) {
            if (key.startsWith(MODERATION) && value is String) stale.add(value)
            if (key.startsWith("studio.") || key.startsWith(TRAFFIC_KEY) || key in restricted) edit.remove(key)
        }
        edit.putString(GENERATION,generation).apply()
        return stale
    }

    fun active(uid: String?): LocalRole? {
        if (uid.isNullOrBlank() || prefs.getString(GENERATION,null) != generation) return null
        return LocalRole.entries.firstOrNull { role ->
            val value = binding(role)
            value.isNotBlank() && prefs.getString(key(uid,role),null) == value &&
                (role != LocalRole.ADMIN || !envelope(uid).isNullOrBlank())
        }
    }

    fun grant(uid: String, role: LocalRole, encrypted: String? = null): String? {
        require(uid.isNotBlank() && binding(role).isNotBlank())
        require(prefs.getString(GENERATION,null) == generation)
        val previous = if (role == LocalRole.ADMIN) envelope(uid) else null
        val edit = prefs.edit().putString(key(uid,role),binding(role))
        if (role == LocalRole.ADMIN) {
            require(!encrypted.isNullOrBlank())
            edit.putString(sealedKey(uid),encrypted)
        }
        edit.remove("studio.failures").remove("studio.wait").apply()
        return previous
    }

    fun lock(uid: String): String? {
        val previous = envelope(uid)
        val edit = prefs.edit().remove(sealedKey(uid))
        LocalRole.entries.forEach { edit.remove(key(uid,it)) }
        edit.apply()
        return previous
    }
}

private fun MusicStore.discardAccess(envelope: String?) {
    if (envelope != null) scope.launch(Dispatchers.IO) { ModerationAccess.discard(envelope) }
}

internal fun MusicStore.reconcileLocalAccess() {
    LocalGrants(preferences).reconcile().forEach { discardAccess(it) }
}

internal fun MusicStore.localRole() = LocalGrants(preferences).active(profile.value?.uid)

internal fun MusicStore.lockLocalAccess() {
    preferences.edit().putBoolean(CarDisplay.ENABLED, false).apply()
    val limit = trafficLimit
    if (limit != null) profile.value?.uid?.let { preferences.edit().putInt(trafficKey(it), -limit).apply() }
    profile.value?.uid?.let { discardAccess(LocalGrants(preferences).lock(it)) }
    disableHqAudio()
}

internal fun MainActivity.promptLocalAccess(refresh: () -> Unit) {
    val uid = store.profile.value?.uid ?: return
    val prefs = store.preferences
    if (BuildConfig.ASIS_ADMIN_VERIFIER.isBlank() && BuildConfig.ASIS_HQ_VERIFIER.isBlank()) {
        toast("В этой сборке коды не настроены")
        return
    }
    val content = ui.column().apply { setPadding(ui.dp(22),ui.dp(20),ui.dp(22),ui.dp(24)) }
    val dialog = bottomSheet(content)
    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    val input = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        isSaveEnabled = false
        importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setSingleLine()
        textSize = 22f
        letterSpacing = .16f
        filters = arrayOf(InputFilter.LengthFilter(12))
        gravity = Gravity.CENTER
        contentDescription = "Код доступа"
        setTextColor(ui.palette.text)
        background = ui.shape(ui.palette.lifted,12).apply { setStroke(ui.dp(1),AppAccents.tint(0x66)) }
    }
    content.addView(ui.row().apply {
        addView(ui.text("Код доступа",23,bold=true),ui.weight())
        addView(ui.icon(Symbol.CLOSE,"Закрыть"){ dialog.dismiss() })
    },ui.full(48))
    content.addView(input, ui.full(60).apply { topMargin=ui.dp(12) })
    val feedback=ui.text("",13,ui.palette.muted).apply { gravity=Gravity.CENTER }
    content.addView(feedback,ui.full(36))
    val submit=ui.button("Открыть",true) {}
    content.addView(submit,ui.full())
    var busy=false
    fun submitCode() {
        if (busy || !dialog.isShowing) return
        val left=prefs.getLong("studio.wait",0L)-System.currentTimeMillis()
        if (left > 0) {
            feedback.text="Повторите через " + ((left+999)/1000) + " с"
            return
        }
        if (input.length() == 0) return
        busy=true
        val chars=CharArray(input.length())
        input.text.getChars(0,chars.size,chars,0)
        input.text.clear()
        input.isEnabled=false
        feedback.text="Проверка…"
        lifecycleScope.launch {
            var pending: String? = null
            val role = try {
                val checked = withContext(Dispatchers.Default) {
                    AccessCode.check(chars, BuildConfig.ASIS_ADMIN_VERIFIER, BuildConfig.ASIS_HQ_VERIFIER) { secret ->
                        pending = ModerationAccess.seal(uid,secret)
                    }
                }
                if (!dialog.isShowing || store.profile.value?.uid != uid) {
                    dialog.dismiss()
                    return@launch
                }
                if (checked != null) {
                    val previous = LocalGrants(prefs).grant(uid,checked,pending)
                    pending = null
                    store.discardAccess(previous)
                }
                checked
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                feedback.text = "Не удалось сохранить доступ. Попробуйте ещё раз"
                input.isEnabled = true
                return@launch
            } finally {
                chars.fill('\u0000')
                store.discardAccess(pending)
                busy = false
            }
            if (role == null) {
                val n=prefs.getInt("studio.failures",0).coerceIn(0,10)+1
                val wait=AccessCode.waitSeconds(n)
                prefs.edit().putInt("studio.failures",n).putLong("studio.wait",System.currentTimeMillis()+1000L*wait).apply()
                feedback.text=if (wait==0) "Код не подошёл" else "Повторите через $wait с"
                input.isEnabled=true
                input.requestFocus()
            } else if (dialog.isShowing) {
                dialog.dismiss()
                refresh()
                if (role == LocalRole.ADMIN) showAdminTools(refresh) else showHqAudio()
            }
        }
    }
    input.setOnEditorActionListener { _,id,_ ->
        if (id==EditorInfo.IME_ACTION_DONE) { submitCode(); true } else false
    }
    submit.setOnClickListener { submitCode() }
    dialog.setOnDismissListener { input.text.clear() }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.show()
    dialog.window?.setLayout(minOf(ui.dp(490),resources.displayMetrics.widthPixels),-2)
    input.requestFocus()
}
