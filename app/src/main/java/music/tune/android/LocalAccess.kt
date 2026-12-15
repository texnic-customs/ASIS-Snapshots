package music.tune.android

import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun LocalRole.binding() = when (this) {
    LocalRole.ADMIN -> BuildConfig.ASIS_ADMIN_VERIFIER
    LocalRole.HQ -> BuildConfig.ASIS_HQ_VERIFIER
}.substringBefore(':')

internal fun MusicStore.localRole(): LocalRole? {
    val uid = profile.value?.uid ?: return null
    if (preferences.getString("studio.owner",null) != uid) return null
    val role = LocalRole.entries.find { it.name == preferences.getString("studio.role",null) } ?: return null
    return role.takeIf { it.binding().isNotBlank() && preferences.getString("studio.binding",null) == it.binding() }
}

internal fun MusicStore.lockLocalAccess() {
    preferences.edit().remove("studio.owner").remove("studio.role").remove("studio.binding").apply()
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
            val role=withContext(Dispatchers.Default) {
                AccessCode.check(chars, BuildConfig.ASIS_ADMIN_VERIFIER, BuildConfig.ASIS_HQ_VERIFIER)
            }
            busy=false
            if (store.profile.value?.uid != uid) { dialog.dismiss(); return@launch }
            if (role == null) {
                val n=prefs.getInt("studio.failures",0).coerceIn(0,10)+1
                val wait=AccessCode.waitSeconds(n)
                prefs.edit().putInt("studio.failures",n).putLong("studio.wait",System.currentTimeMillis()+1000L*wait).apply()
                feedback.text=if (wait==0) "Код не подошёл" else "Повторите через $wait с"
                input.isEnabled=true
                input.requestFocus()
            } else if (dialog.isShowing) {
                prefs.edit().putString("studio.owner",uid).putString("studio.role",role.name)
                    .putString("studio.binding",role.binding()).remove("studio.failures").remove("studio.wait").apply()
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
