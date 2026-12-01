package com.vmharvest.agent.engine

import org.json.JSONArray
import org.json.JSONObject

/** Desktop save_shot applies crop first. Mask coordinates refer to the cropped image. */
data class ShotRegions(val crop: Rect? = null, val masks: List<Rect> = emptyList()) {
    fun withDefaults(defaults: ShotRegions) = ShotRegions(crop ?: defaults.crop, masks.ifEmpty { defaults.masks })

    companion object {
        fun parse(json: JSONObject) = ShotRegions(
            if (json.has("crop")) rectangle(json.opt("crop")) else null,
            if (json.has("masks")) rectangles(json.opt("masks")) else emptyList(),
        )

        fun rectangle(value: Any?): Rect {
            require(value is JSONArray && value.length() == 4) { "截图区域需要四个坐标" }
            val coords = (0..3).map { value.optInt(it, -1) }
            val rect = Rect(coords[0], coords[1], coords[2], coords[3])
            require(rect.left >= 0 && rect.top >= 0 && rect.right > rect.left && rect.bottom > rect.top) {
                "截图区域无效：$rect"
            }
            return rect
        }

        fun rectangles(value: Any?): List<Rect> {
            require(value is JSONArray) { "masks 需要区域列表" }
            return (0 until value.length()).map { rectangle(value.opt(it)) }
        }
    }
}

/** Map a reference rectangle outwards so a scaled mask covers the whole configured region. */
internal fun Rect.toPixels(refWidth: Int, refHeight: Int, width: Int, height: Int): Rect {
    require(refWidth > 0 && refHeight > 0 && right <= refWidth && bottom <= refHeight) {
        "截图区域 $this 超出参考画面 ${refWidth}x$refHeight"
    }
    return Rect(
        (left.toLong() * width / refWidth).toInt(),
        (top.toLong() * height / refHeight).toInt(),
        ((right.toLong() * width + refWidth - 1) / refWidth).toInt(),
        ((bottom.toLong() * height + refHeight - 1) / refHeight).toInt(),
    )
}
