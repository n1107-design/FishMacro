package com.example.fishmacro

/**
 * 낚시 바 한 프레임의 감지 결과. 모든 x 좌표는 캡처 영역(ROI) 기준 픽셀.
 *
 * trackL/trackR : 바 트랙의 좌우 끝
 * pillLeft/Right: 내가 조종하는 막대(알약 모양)의 좌우 끝
 * fishX         : 물고기 표시의 중심 x
 * cy / lineH    : 바의 세로 중심과 높이
 */
data class BarState(
    val trackL: Int,
    val trackR: Int,
    val pillLeft: Int,
    val pillRight: Int,
    val fishX: Int,
    val cy: Int,
    val lineH: Int,
) {
    val pillCenter: Int get() = (pillLeft + pillRight) / 2
    val pillWidth: Int get() = pillRight - pillLeft
}
