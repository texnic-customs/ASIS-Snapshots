package music.tune.android

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

internal fun loginLanding(
    context: Context,
    connecting: Boolean = false,
    failed: Boolean = false,
    cancel: (() -> Unit)? = null,
    openYandex: () -> Unit,
): View {
    val ui = TuneUi(context)
    val screen = context.resources.configuration
    val compact = screen.screenWidthDp > screen.screenHeightDp && screen.screenHeightDp <= 540
    val mark = ui.dp(if (compact) 52 else 108)
    return ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        setBackgroundColor(Color.BLACK)
        val body = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(24), ui.dp(if (compact) 8 else 20), ui.dp(24), ui.dp(if (cancel == null) 32 else 24))
            addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
            addView(android.widget.ImageView(context).apply {
                setImageResource(R.drawable.asis_mark)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(mark, mark))
            addView(ui.space(4))
            addView(ui.text(context.getString(R.string.app_name), if (compact) 22 else 30).apply {
                gravity = Gravity.CENTER
                typeface = ui.display
                letterSpacing = .025f
            }, ui.full())
            if (connecting) addView(ui.text("made by texnic customs",11,ui.palette.muted).apply {
                gravity = Gravity.CENTER
                visibility = View.GONE
                postDelayed({ if (isAttachedToWindow) visibility = View.VISIBLE },650L)
            },ui.full())
            if (!compact) {
                addView(ui.space(20))
                addView(ui.text("Моя волна, поиск и свои версии треков", 16, ui.palette.muted).apply {
                    gravity = Gravity.CENTER
                }, ui.full())
                addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
                addView(ui.space(20))
            } else addView(ui.space(8))
            if (cancel != null) {
                addView(ui.text("Вход ещё одним аккаунтом", 13, ui.palette.muted).apply { gravity = Gravity.CENTER }, ui.full())
                addView(ui.space(20))
            }
            if (failed) {
                addView(ui.text("Войти не получилось. Попробуйте ещё раз.", 13, 0xffff6861.toInt()).apply {
                    gravity = Gravity.CENTER
                }, ui.full())
                addView(ui.space(20))
            }
            val login = ui.button(if (connecting) "Проверяем вход…" else "Войти через Яндекс", primary = true, click = openYandex).apply {
                isEnabled = !connecting
                textSize = 17f
                setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
                background = ui.touch(ui.palette.accent, 12)
            }
            if (compact) {
                addView(login, ui.full())
                addView(ui.space(12))
            }
            addView(ui.text("ASIS работает на основе открытого клиента Tune. Вход через Яндекс. Ключ доступа хранится на телефоне в зашифрованном виде.\n\nДля общих замен плеер обращается к GitHub. Сервис видит IP и ID записи. Отключить можно в настройках.", 13, ui.palette.muted).apply {
                gravity = Gravity.CENTER
            }, ui.full())
            addView(ui.space(16))
            addView(ui.text("Правовая информация",14,ui.palette.accentText).apply {
                minHeight=ui.dp(44)
                gravity=Gravity.CENTER
                isFocusable=true
                setOnClickListener { context.showAsisLegal() }
            },ui.full())
            if (!compact) addView(login, ui.full())
            if (cancel != null) {
                addView(ui.space(4))
                addView(ui.text("Отмена", 16).apply {
                    gravity = Gravity.CENTER
                    isFocusable = true
                    minHeight = ui.dp(48)
                    background = ui.touch()
                    setOnClickListener { cancel() }
                })
            }
        }
        addView(body, ViewGroup.LayoutParams(-1, -2))
    }
}
