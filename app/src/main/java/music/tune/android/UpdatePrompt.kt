package music.tune.android

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/** One user-initiated download. Returning from Settings never launches an installer. */
internal class UpdatePrompt(
    private val activity: MainActivity,
    private val update: AppUpdate
) : DefaultLifecycleObserver {
    private val ui = TuneUi(activity, TuneColors(false))
    private val colors = ui.palette
    private val dialog = Dialog(activity, android.R.style.Theme_Material_Dialog)
    private var download: Job? = null
    private var verified: File? = null
    private var leftScreen = false
    private var requestedPermission = false
    private val scroll = ScrollView(activity)
    private var scrollingHint = false
    private val hint = ui.text("ASIS скачает APK с GitHub и проверит подпись. Установку подтвердите в Android.",
        13, colors.muted).apply {
        setLineSpacing(ui.dp(2).toFloat(), 1f)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progressTintList = ColorStateList.valueOf(colors.accent)
        progressBackgroundTintList = ColorStateList.valueOf(colors.line)
        visibility = View.GONE
    }
    private val later = ui.button("Позже") { dismiss() }.apply {
        setTextColor(colors.accentText)
        background = ui.touch(AppAccents.tint(36), 14)
    }
    private val accept = ui.button("Обновить", primary = true) { confirm() }.apply {
        background = ui.touch(colors.accent, 14)
    }
    val showing get() = dialog.isShowing

    fun show() {
        if (showing || activity.isFinishing || activity.isDestroyed) return
        dialog.setOwnerActivity(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(.64f)
            setGravity(Gravity.CENTER)
        }
        val config = activity.resources.configuration
        val width = minOf(ui.dp(426), (activity.window.decorView.width.takeIf { it > 0 }
            ?: ui.dp(config.screenWidthDp)) - ui.dp(32)).coerceAtLeast(ui.dp(120))
        val inset = ui.dp(if (width < ui.dp(330)) 17 else 22)
        // On very short windows the header and status can scroll too. The actions
        // stay outside the scroll view even with stacked buttons and enlarged fonts.
        scrollingHint = config.screenHeightDp < 490 * maxOf(1f, config.fontScale)
        val padding = ui.dp(if (scrollingHint) 12 else 20)
        val header = ui.column().apply {
            addView(ui.row().apply {
                addView(ImageView(activity).apply {
                    setImageResource(R.drawable.asis_mark)
                    background = ui.shape(Color.BLACK, 12)
                    clipToOutline = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
                addView(ui.text("ASIS", 19, colors.text, true).apply {
                    typeface = ui.display
                }, ui.weight().apply { marginStart = ui.dp(10) })
                val size = String.format(Locale.forLanguageTag("ru"), "%.1f МБ", update.size / 1_000_000.0)
                addView(ui.text(size, 13, colors.muted, true))
            }, ui.full())
            addView(ui.space(18))
            addView(ui.text("Новая версия", 25, bold = true).apply {
                typeface = ui.display
            }, ui.full())
            addView(ui.space(7))
            addView(ui.row().apply {
                addView(ui.text(BuildConfig.VERSION_NAME, 17, colors.muted, true))
                addView(IconView(activity, Symbol.CHEVRON_RIGHT, colors.muted).apply {
                    iconSize = 14
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(ui.dp(28), ui.dp(22)))
                addView(ui.text(update.version, 17, colors.accentText, true))
            }, ui.full())
        }
        val details = ui.column().apply {
            // Reserve room for the thumb even when the file size scrolls with the notes.
            setPaddingRelative(0, 0, ui.dp(10), 0)
        }
        val body = ui.column().apply {
            setPadding(inset, padding, inset, padding)
            background = ui.shape(Color.BLACK, 24).apply {
                setStroke(ui.dp(1), this@UpdatePrompt.colors.line)
            }
            clipToOutline = true
        }
        val top = if (scrollingHint) details else body
        top.addView(header, ui.full())
        if (update.notes.isNotBlank()) {
            top.addView(ui.space(14))
            details.addView(ui.text(update.notes, 15).apply {
                setLineSpacing(ui.dp(3).toFloat(), 1f)
                setPadding(0, ui.dp(2), 0, ui.dp(4))
                val indent = kotlin.math.ceil(paint.measureText("• ")).toInt()
                val styled = SpannableString(update.notes)
                val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                // Limit decorative spans, never the number of readable changes.
                Regex("(?m)^• ").findAll(update.notes).take(256).forEach { match ->
                    val start = match.range.first
                    val end = update.notes.indexOf('\n', start).takeIf { it >= 0 } ?: styled.length
                    styled.setSpan(ForegroundColorSpan(colors.accentText), start, start + 1, flags)
                    styled.setSpan(LeadingMarginSpan.Standard(0, indent), start, end, flags)
                }
                text = styled
            }, ui.full())
        }
        scroll.apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(ui.dp(10))
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(details, FrameLayout.LayoutParams(-1, -2))
        }
        body.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
        val footer = if (scrollingHint) details else body
        footer.addView(ui.space(12))
        footer.addView(ui.divider())
        footer.addView(ui.space(10))
        footer.addView(hint, ui.full())
        body.apply {
            addView(progress, ui.full(15).apply { topMargin = ui.dp(6) })
            addView(ui.space(12))
            if (width < ui.dp(298) || config.fontScale > 1.24f) {
                addView(accept, ui.full())
                addView(ui.space(8))
                addView(later, ui.full())
            } else {
                addView(ui.row().apply {
                    addView(later, ui.weight())
                    addView(accept, LinearLayout.LayoutParams(0, -2, 1.35f).apply { marginStart = ui.dp(10) })
                }, ui.full())
            }
        }
        // A wrap-content dialog should hug short notes and retain a margin on long ones.
        dialog.setContentView(FrameLayout(activity).apply {
            val margin = ui.dp(if (scrollingHint) 8 else 20)
            setPadding(0, margin, 0, margin)
            addView(body, FrameLayout.LayoutParams(-1, -2))
        })
        dialog.setOnDismissListener {
            download?.cancel()
            activity.lifecycle.removeObserver(this)
        }
        dialog.show()
        dialog.window?.setLayout(width, -2)
        activity.lifecycle.addObserver(this)
    }

    fun dismiss() {
        download?.cancel()
        dialog.dismiss()
    }

    override fun onDestroy(owner: LifecycleOwner) = dismiss()
    override fun onPause(owner: LifecycleOwner) { leftScreen = true }
    override fun onResume(owner: LifecycleOwner) {
        if (!requestedPermission || !showing) return
        requestedPermission = false
        ready()
    }

    private fun keepActionsVisible() {
        if (scrollingHint) scroll.post { if (showing) scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun status(message: String, positive: String, error: Boolean = false) {
        hint.setTextColor(if (error) 0xffff92ad.toInt() else colors.muted)
        hint.text = message
        later.text = "Позже"
        accept.text = positive
        accept.visibility = View.VISIBLE
        progress.visibility = View.GONE
        keepActionsVisible()
    }

    private fun foreground() = showing && !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        dialog.window?.decorView?.hasWindowFocus() == true

    private fun canInstall() = activity.packageManager.canRequestPackageInstalls()

    private fun ready() {
        if (canInstall()) status("Подпись проверена. Подтвердите обновление в Android.", "Установить")
        else status("Чтобы продолжить, разрешите установку из ASIS в настройках Android. Затем вернитесь сюда.",
            "Разрешить")
    }

    private fun confirm() {
        if (download?.isActive == true || !foreground()) return
        val apk = verified
        if (apk == null || !apk.isFile) {
            verified = null
            startDownload()
        } else if (canInstall()) {
            install(apk)
        } else {
            requestedPermission = true
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", activity.packageName, null))
            try {
                activity.startActivity(settings)
            } catch (_: RuntimeException) {
                requestedPermission = false
                status("В настройках Android откройте «Установка неизвестных приложений» и выберите ASIS.",
                    "Повторить", error = true)
            }
        }
    }

    private fun startDownload() {
        leftScreen = false
        accept.visibility = View.GONE
        later.text = "Отменить"
        hint.setTextColor(colors.muted)
        hint.text = "Сохраняем личные треки на телефоне…"
        progress.progress = 0
        progress.visibility = View.VISIBLE
        keepActionsVisible()
        download = activity.lifecycleScope.launch {
            try {
                if (!activity.store.personal.prepareForUpdate()) {
                    status("Не удалось сохранить личные треки. Проверьте свободное место.", "Повторить", true)
                    return@launch
                }
                ensureActive()
                hint.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
                hint.text = "Скачиваем обновление…"
                val file = UpdateInstaller.download(activity, update) { percent ->
                    progress.post {
                        if (showing && progress.visibility == View.VISIBLE) {
                            progress.progress = percent
                            hint.text = if (percent == 100) "Проверяем подпись…" else "Загрузка · $percent %"
                        }
                    }
                }
                ensureActive()
                verified = file
                if (!leftScreen && foreground() && canInstall()) install(file) else ready()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = (e as? MusicError)?.message ?: "Не удалось подготовить обновление."
                status(message, "Повторить", true)
            } finally {
                hint.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
        }
    }

    private fun install(file: File) {
        try {
            UpdateInstaller.open(activity, file)
            dismiss()
        } catch (e: MusicError) {
            status(e.message ?: "Не удалось открыть установщик.", "Повторить", true)
        }
    }
}
