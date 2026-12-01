package com.vmharvest.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import org.json.JSONObject

/** The order chooses an ordinary menu, never text, coordinates, or a detection model. */
internal object BusinessMenu {
    enum class Menu(val wire: String, val option: String, val label: String) {
        INVENTORY("open_inventory", "inventory", "背包"),
        ROLE("open_role_info", "role_info", "角色"),
    }

    fun requested(config: JSONObject, options: JSONObject): Menu? {
        val explicit = if (config.has("business_action")) {
            Menu.entries.singleOrNull { it.wire == config.opt("business_action") }
                ?: throw IllegalArgumentException("business_action_unknown")
        } else null
        val selected = options.keys().asSequence().filter { key ->
            options.opt(key) as? Boolean ?: throw IllegalArgumentException("business_options_invalid")
        }.toList()
        if (selected.isEmpty()) return explicit
        val option = Menu.entries.singleOrNull { selected == listOf(it.option) }
            ?: throw IllegalArgumentException("business_options_not_single_menu")
        require(explicit == null || explicit == option) { "business_action_conflict" }
        return option
    }

    data class Labels(val button: OcrClient.Block, val main: OcrClient.Block)

    fun locate(menu: Menu, hints: List<String>, blocks: List<OcrClient.Block>, width: Int, height: Int): Labels {
        fun valid(b: OcrClient.Block) = b.left >= 0 && b.top >= 0 && b.right <= width &&
            b.bottom <= height && b.left < b.right && b.top < b.bottom
        val matches = blocks.filter { it.text == menu.label }
        require(matches.size == 1) { if (matches.isEmpty()) "business_button_missing" else "business_button_ambiguous" }
        val target = matches.single()
        require(valid(target)) { "business_button_bounds_invalid" }
        val main = blocks.firstOrNull { it.text in hints && it.text.isNotBlank() &&
            Menu.entries.none { m -> it.text == m.label } && valid(it) &&
            (it.right <= target.left || it.left >= target.right || it.bottom <= target.top || it.top >= target.bottom)
        } ?: throw IllegalArgumentException("business_main_screen_unconfirmed")
        return Labels(target, main)
    }

    private data class Screen(val width: Int, val height: Int, val rotation: Int)

    @Suppress("DEPRECATION")
    private fun screen(context: Context): Screen? {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return null
        val size = Point()
        display.getRealSize(size)
        return Screen(size.x, size.y, display.rotation)
    }

    private fun unchanged(first: Bitmap, next: Bitmap, box: OcrClient.Block): Boolean {
        val left = (box.left - 4).coerceAtLeast(0)
        val width = (box.right + 4).coerceAtMost(first.width) - left
        val end = (box.bottom + 4).coerceAtMost(first.height)
        val a = IntArray(width)
        val b = IntArray(width)
        for (y in (box.top - 4).coerceAtLeast(0) until end) {
            first.getPixels(a, 0, width, left, y, width, 1)
            next.getPixels(b, 0, width, left, y, width, 1)
            if (!a.contentEquals(b)) return false
        }
        return true
    }

    fun blocked(gamePackage: String, foreground: () -> String, cancelled: () -> Boolean): String? = when {
        cancelled() -> "cancel_requested"
        foreground() != gamePackage -> "business_foreground_changed"
        cancelled() -> "cancel_requested"
        else -> null
    }

    fun execute(context: Context, root: RootShell, gamePackage: String, hints: List<String>,
                config: JSONObject, options: JSONObject, cancelled: () -> Boolean): String? {
        val menu = try { requested(config, options) } catch (invalid: IllegalArgumentException) { return invalid.message }
        if (menu == null) return null
        fun unavailable() = blocked(gamePackage, root::foregroundPackage, cancelled)
        unavailable()?.let { return it }
        val display = screen(context) ?: return "business_display_unavailable"
        val frame = root.screenshot()
        val bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.size) ?: return "business_frame_invalid"
        try {
            if (bitmap.width != display.width || bitmap.height != display.height) return "business_display_mismatch"
            val blocks = EmbeddedOcr.get(context).recognize(frame)
            val hit = try { locate(menu, hints, blocks, bitmap.width, bitmap.height) }
                catch (invalid: IllegalArgumentException) { return invalid.message }
            unavailable()?.let { return it }
            val current = root.screenshot()
            val next = BitmapFactory.decodeByteArray(current, 0, current.size) ?: return "business_frame_invalid"
            try {
                if (next.width != bitmap.width || next.height != bitmap.height || screen(context) != display ||
                    !unchanged(bitmap, next, hit.button) || !unchanged(bitmap, next, hit.main)) {
                    return "business_screen_changed"
                }
            } finally {
                next.recycle()
            }
            unavailable()?.let { return it }
            // Embedded OCR boxes are already in display pixels. Applying reference scaling here would tap the wrong place.
            return if (root.tap(hit.button.centerX, hit.button.centerY)) null else "business_tap_failed"
        } finally {
            bitmap.recycle()
        }
    }
}
