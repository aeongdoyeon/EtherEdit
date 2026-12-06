package com.ourhome.ledger

/** 아기 턱시도 비서 고양이 동작 목록 (res/drawable-nodpi/pet_tux.png 한 칸 40x28). assistant/pet/tux.py로 만듦 */
object PetAnims {
    class Anim(val frames: IntArray, val ms: Long, val dx: Int)
    const val COLS = 12
    const val CW = 40
    const val CH = 28
    val A: Map<String, Anim> = mapOf(
        "sit" to Anim(intArrayOf(0, 1, 2, 3, 4, 5, 6, 7), 420L, 0),
        "wait" to Anim(intArrayOf(8, 9, 10, 11, 12, 13), 380L, 0),
        "listen" to Anim(intArrayOf(14, 15, 16, 17), 300L, 0),
        "think" to Anim(intArrayOf(18, 19, 20, 21, 22, 23), 450L, 0),
        "talk" to Anim(intArrayOf(24, 25, 26, 27), 170L, 0),
        "sleep" to Anim(intArrayOf(28, 29, 30, 31), 900L, 0),
        "pet" to Anim(intArrayOf(32, 33, 34, 35, 36, 37), 220L, 0),
        "work_laptop" to Anim(intArrayOf(38, 39, 40, 41, 42, 43), 160L, 0),
        "work_write" to Anim(intArrayOf(44, 45, 46, 47, 48, 49), 260L, 0),
        "work_search" to Anim(intArrayOf(50, 51, 52, 53, 54, 55), 300L, 0),
        "work_carry" to Anim(intArrayOf(56, 57, 58, 59), 160L, 1),
        "work_phone" to Anim(intArrayOf(60, 61, 62, 63), 200L, 0),
        "work_stamp" to Anim(intArrayOf(64, 65, 66, 67, 68, 69), 230L, 0),
        "send" to Anim(intArrayOf(70, 71, 72, 73, 74, 75), 200L, 0),
        "walk" to Anim(intArrayOf(76, 77, 78, 79), 150L, 1),
        "run" to Anim(intArrayOf(80, 81, 82, 83), 90L, 3),
        "drink" to Anim(intArrayOf(84, 85, 86, 87, 88, 89), 260L, 0),
        "eat" to Anim(intArrayOf(90, 91, 92, 93, 94, 95), 240L, 0),
        "poop" to Anim(intArrayOf(96, 97, 98, 99, 100, 101, 102, 103), 420L, 0),
        "fish" to Anim(intArrayOf(104, 105, 106, 107, 108, 109), 200L, 0),
        "ball" to Anim(intArrayOf(110, 111, 112, 113), 180L, 1),
        "groom" to Anim(intArrayOf(114, 115, 116, 117), 330L, 0),
        "stretch" to Anim(intArrayOf(118, 119, 120), 500L, 0),
        "jump" to Anim(intArrayOf(121, 122, 123, 124), 120L, 2),
    )
}
