package music.tune.android

import android.app.Dialog
import android.view.*
import android.widget.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

internal fun MainActivity.showArtistGallery(card:Card){
    val dialog=Dialog(this,android.R.style.Theme_Material_NoActionBar)
    val root=ui.column()
    val photos=mutableListOf<String>()
    card.cover?.let { photos.add(it.removePrefix("https://").removePrefix("//")) }
    val count=ui.line(card.title,16,bold=true)
    val preview=ui.art(card.cover,1000,false,0)
    val image=preview.getChildAt(1) as ImageView
    image.scaleType=ImageView.ScaleType.FIT_CENTER
    var index=0
    fun show(delta:Int){
        if(photos.isEmpty()){count.text="Фото недоступны";return}
        index=(index+delta+photos.size)%photos.size
        image.scaleX=1f;image.scaleY=1f
        preview.bind(photos[index],1000)
        count.text="${card.title} · ${index+1} / ${photos.size}"
    }
    val gestures=GestureDetector(this,object:GestureDetector.SimpleOnGestureListener(){
        override fun onDown(e:MotionEvent)=true
        override fun onDoubleTap(e:MotionEvent):Boolean{
            val zoom=if(image.scaleX>1f)1f else 2f
            image.pivotX=e.x;image.pivotY=e.y
            image.scaleX=zoom;image.scaleY=zoom;return true
        }
        override fun onFling(a:MotionEvent?,b:MotionEvent,vx:Float,vy:Float):Boolean{
            if(kotlin.math.abs(vx)>kotlin.math.abs(vy))show(if(vx<0)1 else -1)
            else if(vy>0)dialog.dismiss()
            return true
        }
    })
    preview.setOnTouchListener { _,e->gestures.onTouchEvent(e) }
    root.addView(ui.row().apply {
        addView(ui.icon(Symbol.BACK,"Назад"){show(-1)})
        addView(count,ui.weight())
        addView(ui.icon(Symbol.CHEVRON_RIGHT,"Дальше"){show(1)})
        addView(ui.icon(Symbol.CLOSE,"Закрыть"){dialog.dismiss()})
    },ui.full(58))
    root.setBackgroundColor(ui.palette.background)
    root.addView(preview,LinearLayout.LayoutParams(-1,0,1f))
    dialog.setContentView(root);dialog.show();show(0)
    val job=lifecycleScope.launch{
        val more=runCatching { store.online { artistPhotos(card.id) } }.getOrNull().orEmpty()
        if(dialog.isShowing){photos+=more.filterNot(photos::contains);show(0)}
    }
    dialog.setOnDismissListener { job.cancel() }
}
