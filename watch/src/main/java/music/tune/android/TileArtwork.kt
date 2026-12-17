package music.tune.android

import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils

/** A single RGB565 layer keeps artwork, text and icons below 256 KiB on round screens.
 * The tile supplies real accessible touch targets above it. Coordinates are in 192 dp. */
internal object TileArtwork {
    const val SIZE = 352
    private val pink = 0xffff287d.toInt()
    fun draw(song: WatchPhoneState?, cover: Bitmap?, hint: String): Bitmap {
        val surface = Bitmap.createBitmap(SIZE,SIZE,Bitmap.Config.RGB_565)
        val c = Canvas(surface)
        c.scale(SIZE/192f,SIZE/192f)
        val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { textAlign = Paint.Align.CENTER }
        fun label(value:String, baseline:Float, size:Float, width:Float, color:Int, weight:Int) {
            text.textSize=size
            text.color=color
            text.typeface=Typeface.create(Typeface.SANS_SERIF,weight,false)
            val line=value.replace('\n',' ').replace('\r',' ').trim()
            c.drawText(TextUtils.ellipsize(line,text,width,TextUtils.TruncateAt.END).toString(),96f,baseline,text)
        }
        fun circle(x:Float,y:Float,r:Float,color:Int) {
            brush.style=Paint.Style.FILL
            brush.color=color
            c.drawCircle(x,y,r,brush)
        }
        fun wave(x:Float,y:Float) {
            brush.color=pink
            brush.style=Paint.Style.STROKE
            brush.strokeWidth=2.3f
            brush.strokeCap=Paint.Cap.ROUND
            c.drawPath(Path().apply {
                moveTo(x-17,y+2)
                cubicTo(x-9,y+2,x-9,y+3,x-5,y-6)
                cubicTo(x-1,y-16,x+2,y-2,x+7,y+6)
                cubicTo(x+10,y+11,x+10,y+2,x+17,y+2)
                moveTo(x-4,y+1)
                lineTo(x+3,y+1)
            },brush)
            brush.style=Paint.Style.FILL
        }
        val glow = if (cover!=null && !cover.isRecycled && cover.config != Bitmap.Config.HARDWARE) {
            val tone=cover.getPixel(cover.width/2,cover.height/3)
            Color.rgb(32+Color.red(tone)/4,19+Color.green(tone)/5,36+Color.blue(tone)/4)
        } else 0xff4b142f.toInt()
        brush.shader=RadialGradient(65f,32f,141f,glow,0xff08080d.toInt(),Shader.TileMode.CLAMP)
        c.drawRect(0f,0f,192f,192f,brush)
        brush.shader=null
        if (song==null) {
            circle(96f,72f,28f,0xff1a161e.toInt())
            wave(96f,72f)
            label("ASIS",124f,20f,140f,Color.WHITE,900)
            label(hint,145f,12f,140f,pink,700)
            return surface
        }
        val dst=RectF(39f,24f,97f,82f)
        c.save()
        c.clipPath(Path().apply {addRoundRect(dst,12f,12f,Path.Direction.CW)})
        if(cover!=null && !cover.isRecycled) {
            val x=(cover.width-cover.height).coerceAtLeast(0)/2
            val y=(cover.height-cover.width).coerceAtLeast(0)/2
            c.drawBitmap(cover,Rect(x,y,cover.width-x,cover.height-y),dst,brush)
        } else {
            brush.color=0xff121016.toInt()
            c.drawRect(dst,brush)
            wave(68f,53f)
        }
        c.restore()
        circle(133f,53f,22f,if(song.liked) pink else 0xff2e2933.toInt())
        brush.style=if(song.liked) Paint.Style.FILL else Paint.Style.STROKE
        brush.strokeWidth=2.25f
        brush.strokeJoin=Paint.Join.ROUND
        brush.color=if(song.liked) Color.WHITE else pink
        c.drawPath(Path().apply {
            moveTo(133f,63f)
            cubicTo(129f,59f,121.5f,54f,121.5f,49.5f)
            cubicTo(121.5f,42.5f,129.5f,41f,133f,46.6f)
            cubicTo(136.5f,41f,144.5f,42.5f,144.5f,49.5f)
            cubicTo(144.5f,54f,137f,59f,133f,63f)
            close()
        },brush)
        label(song.title,99f,14.4f,163f,Color.WHITE,800)
        label(song.artist,113.5f,10.6f,158f,0xffc7c5cf.toInt(),500)
        fun transport(x:Float,right:Boolean){
            circle(x,146f,18f,0xff26262e.toInt())
            c.save()
            c.translate(x,146f)
            if(!right)c.scale(-1f,1f)
            brush.color=Color.WHITE
            c.drawPath(Path().apply {moveTo(-6f,-6f); lineTo(3f,0f); lineTo(-6f,6f);close()},brush)
            c.drawRoundRect(3.4f,-6f,5.9f,6f,1f,1f,brush)
            c.restore()
        }
        transport(47f,false)
        transport(145f,true)
        circle(96f,146f,22f,pink)
        brush.color=Color.BLACK
        if(song.playing){
            c.drawRoundRect(89f,137.5f,94f,154.5f,1.3f,1.3f,brush)
            c.drawRoundRect(98f,137.5f,103f,154.5f,1.3f,1.3f,brush)
        } else c.drawPath(Path().apply {moveTo(90f,136f);lineTo(105f,146f);lineTo(90f,156f);close()},brush)
        return surface
    }
}
