package music.tune.android

// Independent watch releases do not add empty entries to the phone changelog.
internal val watchReleaseHistory = listOf(
    ReleaseSummary("2.3.0", listOf(), listOf(
        "Управляйте телефоном с часов или слушайте на часах. Для сенсорного безеля начните движение сверху, чтобы изменить громкость, или снизу для перемотки."
    )),
    ReleaseSummary("2.2.2", listOf(), listOf(
        "Сенсорное кольцо подстраивается под размер экрана. Начните сверху для громкости или снизу для перемотки. Переход через середину не меняет действие.",
        "В настройках безеля выберите чувствительность. При вращении видны активная дуга и громкость или время трека."
    ))
) + releaseHistory
