package com.zeroplay.app.player

object PlayerSkins {

    /** Zero Player skin (custom frosted glass HUD overlay). */
    const val ZERO_PLAYER = "zero_player"

    val ALL = listOf(ZERO_PLAYER)

    const val FALLBACK = ZERO_PLAYER

    fun normalize(key: String?): String = ZERO_PLAYER

    fun isFlat(key: String?): Boolean = true

    fun label(key: String?): String = "Zero Player"

    fun description(key: String?): String =
        "Frosted glass HUD — right action rail, green play glow, and finish time"

    // ---- Synchronous mirror --------------------------------------------------

    @Volatile
    private var currentKey: String = FALLBACK

    fun setCurrent(key: String?) {
        currentKey = normalize(key)
    }

    fun current(): String = currentKey

    // ---- Presentation spec ---------------------------------------------------

    class SkinSpec(
        val topBarBackground: Int,
        val bottomBarBackground: Int,
        val pillBackground: Int,
        val pillTextDp: Float,
        val pillPadH: Int,
        val pillPadV: Int,
        val pillMargin: Int,
        val accentPillRadius: Float,
        val playTreatment: PlayTreatment,
        val playSizeDp: Int,
        val deckMarginDp: Int,
        val topBarPadBottom: Int,
    )

    enum class PlayTreatment { RING, PLAIN, SOLID, GLOW, WHITE }

    fun spec(key: String?): SkinSpec = SkinSpec(
        topBarBackground = 0,
        bottomBarBackground = 0,
        pillBackground = com.zeroplay.app.R.drawable.pill_flat_ripple,
        pillTextDp = 13f,
        pillPadH = 10,
        pillPadV = 6,
        pillMargin = 5,
        accentPillRadius = 12f,
        playTreatment = PlayTreatment.WHITE,
        playSizeDp = 64,
        deckMarginDp = 0,
        topBarPadBottom = 12,
    )
}
