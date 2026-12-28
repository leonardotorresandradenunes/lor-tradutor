package com.lortradutor.app

import androidx.annotation.DrawableRes

object MascotDrawables {
    @DrawableRes
    val jenifferPeterPan: Int = R.drawable.mascot_lorbot

    @DrawableRes
    val jeniffer: Int = R.drawable.mascot_lorbot

    val defaultMascot: MascotType = MascotType.PETER_PAN

    val availableMascots: List<MascotType> = listOf(
        MascotType.PETER_PAN,
        MascotType.LOR_BOT,
        MascotType.OWL,
        MascotType.FOX,
        MascotType.CAT,
        MascotType.ORB
    )
}
