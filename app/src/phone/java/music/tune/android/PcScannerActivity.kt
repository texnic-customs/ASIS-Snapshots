package music.tune.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.*
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.Size

/** Phone only. Return the payload to the existing pairing and consent screen. */
class PcScannerActivity : Activity() {
    private lateinit var preview: BarcodeView
    private lateinit var hint: TextView
    private val accent get() = AppAccents.current.color
    private val remote by lazy { intent.getBooleanExtra("remote", false) }
    private var running = false
    private var failed = false
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun allowed() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff101015.toInt())
            fitsSystemWindows = true
        }
        fun label(value: String, sp: Int, bold: Boolean = false) = TextView(this).apply {
            text = value
            textSize = sp.toFloat()
            setTextColor(if (bold) Color.WHITE else 0xffc7c7d2.toInt())
            gravity = Gravity.CENTER
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        val header = FrameLayout(this)
        header.addView(label(if (remote) "Пульт компьютера" else "Обмен библиотекой", 18, true).apply {
            setPadding(dp(50), 0, dp(50), 0)
        }, FrameLayout.LayoutParams(-1,-1))
        header.addView(label("×", 32).apply {
            contentDescription = "Закрыть"
            setOnClickListener { finish() }
        }, FrameLayout.LayoutParams(dp(52),-1,Gravity.END))
        root.addView(header, LinearLayout.LayoutParams(-1, dp(60)))

        preview = BarcodeView(this).apply {
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            addStateListener(object : CameraPreview.StateListener {
                override fun cameraError(error: Exception) = unavailable()
                override fun previewSized() {}
                override fun previewStarted() {}
                override fun previewStopped() {}
                override fun cameraClosed() {}
            })
        }
        val guide = object : View(this) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val bounds = RectF()
            val path = Path()
            override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
                val side = minOf(dp(332), (minOf(w,h)*.82f).toInt())
                preview.framingRectSize = Size(side,side)
                val left = (w-side)/2f
                val top = (h-side)/2f
                bounds.set(left,top,left+side,top+side)
                path.reset()
                path.fillType = Path.FillType.EVEN_ODD
                path.addRect(0f,0f,w.toFloat(),h.toFloat(),Path.Direction.CW)
                path.addRoundRect(bounds,dp(22).toFloat(),dp(22).toFloat(),Path.Direction.CW)
            }
            override fun onDraw(canvas: Canvas) {
                p.style = Paint.Style.FILL
                p.color = 0x9907080e.toInt()
                canvas.drawPath(path,p)
                p.style = Paint.Style.STROKE
                p.strokeCap = Paint.Cap.ROUND
                p.strokeWidth = dp(1).toFloat()
                p.color = 0x66ffffff
                val r = minOf(dp(22).toFloat(),bounds.width()/6)
                canvas.drawRoundRect(bounds,r,r,p)
                p.color = accent
                p.strokeWidth = dp(4).toFloat()
                canvas.save()
                repeat(4) {
                    val x=bounds.left
                    val y=bounds.top
                    canvas.drawArc(x,y,x+2*r,y+2*r,180f,90f,false,p)
                    canvas.drawLine(x,y+r,x,y+2*r,p)
                    canvas.drawLine(x+r,y,x+2*r,y,p)
                    canvas.rotate(90f,bounds.centerX(),bounds.centerY())
                }
                canvas.restore()
            }
        }
        val camera = FrameLayout(this).apply { addView(preview); addView(guide) }
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16),dp(10),dp(16),dp(14))
        }
        footer.addView(label("Наведите камеру на QR-код",19,true))
        hint = label(if (remote) "На ПК откройте «Пульт по Wi-Fi»" else "На ПК откройте обмен библиотекой",14)
        hint.setPadding(0,dp(6),0,dp(12))
        footer.addView(hint)
        footer.addView(label(if (remote) "Вернуться к пульту" else "Ввести код вручную",15,true).apply {
            setOnClickListener { finish() }
            setPadding(dp(20),0,dp(20),0)
            background = GradientDrawable().apply { setColor(0xff303038.toInt()); cornerRadius = dp(25).toFloat() }
        }, LinearLayout.LayoutParams(-2,dp(48)))
        val body = LinearLayout(this)
        val wide = resources.configuration.screenWidthDp > resources.configuration.screenHeightDp
        body.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        body.addView(camera,if(wide) LinearLayout.LayoutParams(0,-1,1f) else LinearLayout.LayoutParams(-1,0,1f))
        val scroll = ScrollView(this).apply { addView(footer); isFillViewport = wide }
        body.addView(scroll,if(wide) LinearLayout.LayoutParams(minOf(dp(310),resources.displayMetrics.widthPixels*2/5),-1)
            else LinearLayout.LayoutParams(-1,-2))
        root.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        if (!allowed() && state == null) requestPermissions(arrayOf(Manifest.permission.CAMERA),10)
    }

    private fun unavailable() {
        failed = true
        hint.text = "Камера недоступна. Проверьте разрешение в настройках телефона."
    }

    private fun startCamera() {
        if (running || failed || !allowed() || isFinishing) return
        running = true
        preview.decodeSingle { code ->
            if (running && !isFinishing) {
                setResult(RESULT_OK,Intent().putExtra("SCAN_RESULT",code.text))
                finish()
            }
        }
        preview.resume()
    }

    override fun onRequestPermissionsResult(code:Int, permissions:Array<out String>, results:IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if (code == 10) {
            if (!allowed()) unavailable() else if (hasWindowFocus()) startCamera()
        }
    }

    override fun onResume() { super.onResume(); startCamera() }
    override fun onWindowFocusChanged(focus:Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus && ::preview.isInitialized && !isFinishing) startCamera()
    }
    override fun onPause() {
        running = false
        preview.stopDecoding()
        preview.pause()
        super.onPause()
    }
}
