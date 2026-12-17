package music.tune.android

/** UI ownership of the temporary stereo correction. Does not touch the player. */
internal class SqPreview {
    var mix = SqMix()
        private set

    fun apply(value: SqMix) {
        mix = value
        SqScene.mix = value
    }

    fun clear() {
        // A dismiss callback may arrive after the next surface has taken over.
        if (SqScene.mix === mix) SqScene.mix = SqScene.saved
        mix = SqMix()
    }
}
