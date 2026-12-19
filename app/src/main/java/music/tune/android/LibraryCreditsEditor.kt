package music.tune.android

import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/** Reusable draft for an upload and a metadata-only edit. The parent owns
 * the revision and the final public confirmation. */
internal fun MainActivity.editLibraryCredits(
    initial:LibraryCredits, album:String, active:()->Boolean, save:(LibraryCredits)->Unit
) {
    val sheet=ToolPanel(this,"Сведения о записи")
    val people=mutableListOf<Pair<EditText,EditText>>()
    fun allowed()=sheet.sheet.isShowing && active()
    fun field(label:String,v:String,numeric:Boolean=false)=EditText(this).apply {
        hint=label
        contentDescription=label
        setSingleLine()
        isSaveEnabled=false
        if(numeric)inputType=InputType.TYPE_CLASS_NUMBER
        setText(v)
        setTextColor(ui.palette.text)
        setHintTextColor(ui.palette.muted)
    }
    val title=field("Название песни",initial.song)
    sheet.list.addView(title,ui.full())
    val disc=field("Диск",initial.disc.takeIf { it>0 }?.toString().orEmpty(),true)
    val position=field("Номер трека",initial.position.takeIf { it>0 }?.toString().orEmpty(),true)
    if(album!="0") {
        sheet.note("Альбом #$album. Для добавленной песни укажите диск и место на нём. Пустые поля сбрасывают порядок.")
        sheet.list.addView(ui.row().apply {
            addView(disc,ui.weight())
            addView(position,ui.weight())
        },ui.full())
    }
    sheet.section("Исполнители")
    sheet.note("Первый исполнитель основной. Введите имя и нажмите на лупу, чтобы выбрать артиста. Неизвестный ID можно оставить пустым.")
    val list=ui.column()
    sheet.list.addView(list,ui.full())
    fun add(card:Card?) {
        if(people.size>=8 && card==null) return toast("Можно добавить до восьми исполнителей")
        val name=field("Имя исполнителя",card?.title.orEmpty())
        val id=field("ID исполнителя",card?.id.orEmpty().takeIf(LibraryCredits.artistId::matches).orEmpty(),true)
        name.doAfterTextChanged { if(id.text.isNotEmpty())id.setText("") }
        val pair=name to id
        people.add(pair)
        val block=ui.column()
        block.addView(ui.row().apply {
            addView(name,ui.weight())
            addView(ui.icon(Symbol.SEARCH,"Найти исполнителя") {
                if(!allowed())return@icon
                val q=name.text.toString().trim()
                if(q.isEmpty())return@icon toast("Введите имя исполнителя")
                lifecycleScope.launch {
                    val cards=optional { store.online { search(q,"artist",0).cards.filter {
                        it.kind==Kind.ARTIST && LibraryCredits.artistId.matches(it.id) } } }.orEmpty()
                    if(!allowed() || pair !in people || name.text.toString().trim()!=q)return@launch
                    if(cards.isEmpty())return@launch toast("Исполнитель не найден. Проверьте имя и подключение.")
                    AlertDialog.Builder(this@editLibraryCredits)
                        .setItems(cards.map { it.title+" · #"+it.id }.toTypedArray()) { _,i ->
                            if(allowed() && pair in people) {
                                name.setText(cards[i].title)
                                id.setText(cards[i].id)
                            }
                        }.show()
                }
            })
        },ui.full())
        block.addView(ui.row().apply {
            addView(id,ui.weight())
            addView(ui.icon(Symbol.CLOSE,"Убрать исполнителя") {
                list.removeView(block)
                people.remove(pair)
            })
        },ui.full())
        list.addView(block,ui.full().apply { bottomMargin=ui.dp(10) })
    }
    initial.artists.forEach(::add)
    if(people.isEmpty())add(null)
    sheet.row("Добавить исполнителя"){add(null)}
    sheet.row("Применить к записи","Перед публикацией вы увидите все изменения") {
        if(!allowed())return@row
        fun number(field:EditText):Int {
            val v=field.text.toString().trim()
            return if(v.isEmpty())0 else v.toIntOrNull() ?: -1
        }
        val result=LibraryCredits(title.text.toString().trim(),people.map { (name,id) ->
            Card(Kind.ARTIST,id.text.toString().trim(),name.text.toString().trim())
        },number(disc),number(position))
        result.check(album)?.let { return@row toast(it) }
        save(result)
        sheet.sheet.dismiss()
    }
    sheet.show()
}
