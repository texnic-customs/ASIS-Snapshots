package music.tune.android

internal const val HOME_SEED = "user:onyourwave"
internal const val HOME_LABEL = "Моя волна"
internal const val HOME_IDLE_TITLE = "Главная"

internal fun isHomeReturn(label: String): Boolean {
    val normalized = label.trim().trimEnd('.', '!', '…')
    return normalized.equals("Назад к привычному", true) ||
        normalized.equals("Вернуться к привычному", true) ||
        normalized.equals("Вернуться к Моей волне", true)
}

internal fun Card.stationSeeds(): List<String> = when {
    lookupArtist -> emptyList()
    kind == Kind.ARTIST -> listOf("artist:" + id)
    else -> seeds.filter(String::isNotBlank).ifEmpty { id.split(',').filter(String::isNotBlank) }
}

internal data class HomeStation(val title: String, val showsTrack: Boolean, val canReturn: Boolean) {
    val settingsShortcut get() = showsTrack && !canReturn && title == HOME_LABEL
}

internal fun PlayContext.homeStation(
    hasTrack: Boolean = kind != "various" || !item.isNullOrBlank() || name.isNotBlank(),
): HomeStation {
    if (!hasTrack) return HomeStation(HOME_IDLE_TITLE, false, false)
    val label = name.trim()
    if (kind != "radio") {
        // Search context.item contains the query. It must not be used as a title.
        val source = when {
            kind == "search" -> "Из поиска"
            label.isNotBlank() && !label.equals(HOME_LABEL, true) && !isHomeReturn(label) -> label
            kind == "artist" -> "Исполнитель"
            kind == "album" -> "Альбом"
            kind == "playlist" -> "Плейлист"
            else -> "Сейчас играет"
        }
        return HomeStation(source, true, true)
    }
    val personal = (item == HOME_SEED || item.isNullOrBlank()) &&
        (label.isBlank() || label.equals(HOME_LABEL, true) || isHomeReturn(label))
    if (personal) return HomeStation(HOME_LABEL, true, false)
    val title = label.removePrefix("Волна по исполнителю ").removePrefix("Волна по треку ")
        .removePrefix("Волна по плейлисту ").removePrefix("Волна по альбому ")
        .removeSurrounding("«", "»").trim().ifBlank { "Подборка" }
    return HomeStation(title, true, true)
}

internal fun stationHeading(label: String, narrow: Boolean): String {
    if (!narrow || label.length <= 10) return label
    val space = label.indices.filter { label[it] == ' ' }.minByOrNull {
        kotlin.math.abs(label.length - 2*it)
    } ?: return label
    return label.take(space).trimEnd() + "\n" + label.drop(space+1).trimStart()
}
