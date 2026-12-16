package music.tune.android

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Retain progress across screen changes without holding a reference to the Activity. */
internal class BatchProgress : ViewModel() {
    var pickerOwner: String? = null
    data class State(val count: Int, val total: Int, val summary: String? = null)
    val state = MutableStateFlow<State?>(null)
    private var job: Job? = null

    fun run(store: MusicStore, uris: List<Uri>) {
        if (job?.isActive == true) return
        val total = minOf(ImportLimits.batch,uris.size)
        state.value = State(0,total)
        job = viewModelScope.launch {
            try {
                val report = store.personal.importBatch(uris) { count, all -> state.value = State(count,all) }
                state.value = State(total,total,report.message)
            } catch (c: CancellationException) {
                state.value = null
                throw c
            } catch (e: Exception) {
                state.value = State(0,total,"Не удалось завершить добавление. Проверьте выбранные файлы")
            }
        }
    }
    fun stop() { job?.cancel() }
}