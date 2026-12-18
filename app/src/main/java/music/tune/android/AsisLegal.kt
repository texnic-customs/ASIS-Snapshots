package music.tune.android

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.widget.ScrollView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

private val notices = listOf(
    "GNU GPL v3" to "legal/GPL-3.0.txt",
    "Onest · SIL OFL" to "fonts/Onest-OFL.txt",
    "Unbounded · SIL OFL" to "fonts/Unbounded-OFL.txt",
    "Apache 2.0" to "legal/Apache-2.0.txt"
)

/** The same offline text is available before login and on the watch. */
internal fun Context.showAsisLegal() {
    val context = this
    val ui = TuneUi(context)
    val dialog = Dialog(context, R.style.TuneTheme)
    dialog.window?.let { WindowCompat.setDecorFitsSystemWindows(it,false) }
    val scroll = ScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(ui.palette.background)
    }
    val body = ui.column()
    scroll.addView(body)
    ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val pad = ui.dp(if (BuildConfig.IS_WATCH) 32 else 20)
        view.setPadding(pad+bars.left,pad+bars.top,pad+bars.right,pad+bars.bottom)
        insets
    }
    fun textLine(s:String, heading:Boolean=false, action:(()->Unit)?=null) {
        val color = when { action!=null -> ui.palette.accentText; heading -> ui.palette.text; else -> ui.palette.muted }
        val size = if (BuildConfig.IS_WATCH) (if (heading) 16 else 13) else (if (heading) 21 else 15)
        val label = ui.text(s,size,color,heading).apply {
            maxLines = Int.MAX_VALUE
            ellipsize = null
            setLineSpacing(ui.dp(2).toFloat(),1f)
            if (BuildConfig.IS_WATCH) gravity = Gravity.CENTER
            if (action!=null) {
                isFocusable = true
                minHeight = ui.dp(44)
                gravity = gravity or Gravity.CENTER_VERTICAL
                background = ui.touch()
                setOnClickListener { action() }
            }
        }
        body.addView(label,ui.full().apply { topMargin = ui.dp(if(heading) 20 else 8) })
    }
    fun show(page:String?) {
        body.removeAllViews()
        if (page == null) {
            textLine("ASIS "+BuildConfig.VERSION_NAME,true)
            textLine("Закрыть") { dialog.dismiss() }
        } else textLine("К правовой информации") { show(null) }
        val words = assets.open(page ?: "legal/asis.txt").bufferedReader().use { it.readText() }
        if (page!=null) textLine(words)
        else {
            for (s in words.lineSequence().filter { it.isNotBlank() }) when {
                s.startsWith("# ") -> textLine(s.drop(2),true)
                s.startsWith("@") -> {
                    val url = s.substringAfter('|')
                    textLine(s.substringBefore('|').drop(1)+" ↗") {
                        if (url.startsWith("https://")) runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))
                        }.onFailure { Toast.makeText(context,url,Toast.LENGTH_LONG).show() }
                    }
                }
                else -> textLine(s)
            }
            textLine("Лицензии без сети",true)
            for ((title,path) in notices) textLine(title) { show(path) }
        }
        textLine("Закрыть") { dialog.dismiss() }
        scroll.post { scroll.scrollTo(0,0) }
    }
    dialog.setContentView(scroll)
    dialog.show()
    dialog.window?.setLayout(-1,-1)
    show(null)
}
