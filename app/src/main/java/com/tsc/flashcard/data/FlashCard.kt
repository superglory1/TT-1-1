package com.tsc.flashcard.data

import java.util.UUID

data class FlashCard(
    val id: String = UUID.randomUUID().toString(),
    var part: Int,
    var no: Int,
    var question: String,
    var answer: String,
    var level: Int = 1 // 1..4 (L1..L4), defaults to L1
) {
    fun levelLabel(): String = "L${level.coerceIn(1, 4)}"
}
