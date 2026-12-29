package com.eopeter.fluttermapboxnavigation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.mapbox.geojson.Point
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * The colours and pictures on the map, the same on the phone and in the
 * car. Drawn for the screen [context] is for.
 */
class MapArt(context: Context) {
    companion object {
        val ROUTE = Color.parseColor("#2463EB")
        val TRAFFIC_MODERATE = Color.parseColor("#F0A91B")
        val TRAFFIC_HEAVY = Color.parseColor("#C8402F")
        val TRAFFIC_SEVERE = Color.parseColor("#9E3325")

        // The part of the route already driven: the route's own blue,
        // faded towards the map it lies on. Pale on the day map, dim on
        // the night one. iOS uses the same.
        val TRAVELLED_DAY = Color.parseColor("#A9BFEC")
        val TRAVELLED_NIGHT = Color.parseColor("#2E3F66")

        // The edge of the route line. White lifts it off the day map; on
        // the night map a white edge glared, so it is a deeper blue there.
        val CASING_DAY = Color.WHITE
        val CASING_NIGHT = Color.parseColor("#122F78")
        val GREEN = Color.parseColor("#2B7348")
        val BUILDING_FILL = Color.parseColor("#BFDCCB")
        val INK = Color.parseColor("#2B2B2B")
        val LEFT_ROUTE = Color.parseColor("#8E8B83")
        val TIP = Color.parseColor("#1E1E1C")
        val TIP_GREEN = Color.parseColor("#1F5A37")

        /** Round [center], [radius] metres off. */
        fun circle(center: Point, radius: Double): List<Point> {
            val steps = 48
            val latMetres = 111_320.0
            val lngMetres = latMetres * cos(center.latitude() * PI / 180)
            return (0..steps).map { step ->
                val angle = step.toDouble() / steps * 2 * PI
                Point.fromLngLat(
                    center.longitude() + radius * sin(angle) / lngMetres,
                    center.latitude() + radius * cos(angle) / latMetres,
                )
            }
        }
    }

    private val density = context.resources.displayMetrics.density

    fun dp(value: Float) = value * density

    fun puck(): Bitmap {
        val size = dp(48f).toInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val c = size / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.argb(56, 43, 115, 72)
        canvas.drawCircle(c, c, c, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(c, c, dp(16f), paint)
        paint.color = GREEN
        canvas.drawCircle(c, c, dp(13f), paint)
        paint.color = Color.WHITE
        val arrow = Path().apply {
            moveTo(c, c - dp(7.5f))
            lineTo(c + dp(6f), c + dp(6.5f))
            lineTo(c, c + dp(3.5f))
            lineTo(c - dp(6f), c + dp(6.5f))
            close()
        }
        canvas.drawPath(arrow, paint)
        return bitmap
    }

    fun pin(label: String, current: Boolean): Bitmap {
        val diameter = dp(if (current) 44f else 32f)
        val halo = if (current) dp(6f) else 0f
        val size = (diameter + halo * 2 + dp(4f)).toInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val c = size / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        if (current) {
            paint.color = Color.argb(115, 43, 115, 72)
            canvas.drawCircle(c, c, diameter / 2 + halo, paint)
        }
        paint.color = INK
        canvas.drawCircle(c, c, diameter / 2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2.5f)
        paint.color = Color.WHITE
        canvas.drawCircle(c, c, diameter / 2 - dp(1.25f), paint)
        paint.style = Paint.Style.FILL
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp(if (current) 19f else 15f)
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, c, c - (paint.descent() + paint.ascent()) / 2, paint)
        return bitmap
    }

    /** The other driver: a blue disc with a person, and a tag saying who. */
    fun partner(tag: String): Bitmap {
        val disc = dp(32f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp(14f)
        paint.textAlign = Paint.Align.CENTER
        val tagWidth = if (tag.isEmpty()) 0f else paint.measureText(tag) + dp(16f)
        val tagHeight = if (tag.isEmpty()) 0f else dp(26f)
        val width = max(disc + dp(4f), tagWidth + dp(4f))
        val height = disc + dp(4f) + if (tag.isEmpty()) 0f else tagHeight + dp(6f)
        val bitmap = Bitmap.createBitmap(width.toInt(), height.toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val cx = width / 2
        val cy = disc / 2 + dp(2f)
        paint.color = ROUTE
        canvas.drawCircle(cx, cy, disc / 2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2.5f)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, disc / 2 - dp(1.25f), paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy - dp(4.5f), dp(4.5f), paint)
        canvas.drawRoundRect(
            RectF(cx - dp(8f), cy + dp(1.5f), cx + dp(8f), cy + dp(10f)),
            dp(7f), dp(7f), paint,
        )
        if (tag.isNotEmpty()) {
            val rect = RectF(cx - tagWidth / 2, disc + dp(8f), cx + tagWidth / 2, disc + dp(8f) + tagHeight)
            canvas.drawRoundRect(rect, dp(8f), dp(8f), paint)
            paint.color = INK
            canvas.drawText(tag, rect.centerX(), rect.centerY() - (paint.descent() + paint.ascent()) / 2, paint)
        }
        return bitmap
    }

    /** A rounded tag in [fill] with white text; [pointer] adds a tail pointing down. */
    fun tag(text: String, fill: Int, pointer: Boolean): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp(if (pointer) 14f else 16f)
        paint.textAlign = Paint.Align.CENTER
        val width = paint.measureText(text) + dp(24f)
        val height = dp(if (pointer) 31f else 36f)
        val tail = if (pointer) dp(9f) else 0f
        val bitmap = Bitmap.createBitmap(
            (width + dp(4f)).toInt(),
            (height + tail + dp(4f)).toInt(),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        val rect = RectF(dp(2f), dp(2f), dp(2f) + width, dp(2f) + height)
        paint.color = fill
        canvas.drawRoundRect(rect, dp(if (pointer) 9f else 12f), dp(if (pointer) 9f else 12f), paint)
        if (pointer) {
            canvas.drawPath(
                Path().apply {
                    moveTo(rect.centerX() - dp(8f), rect.bottom - 1)
                    lineTo(rect.centerX(), rect.bottom + tail)
                    lineTo(rect.centerX() + dp(8f), rect.bottom - 1)
                    close()
                },
                paint,
            )
        }
        paint.color = Color.WHITE
        canvas.drawText(text, rect.centerX(), rect.centerY() - (paint.descent() + paint.ascent()) / 2, paint)
        return bitmap
    }

    /** A signal head: dark, white-edged, red over amber over green. */
    fun trafficLight(): Bitmap {
        val width = dp(17f)
        val height = dp(38f)
        val bitmap = Bitmap.createBitmap((width + dp(4f)).toInt(), (height + dp(4f)).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val rect = RectF(dp(2f), dp(2f), dp(2f) + width, dp(2f) + height)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = TIP
        canvas.drawRoundRect(rect, dp(6f), dp(6f), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2f)
        paint.color = Color.WHITE
        canvas.drawRoundRect(rect, dp(6f), dp(6f), paint)
        paint.style = Paint.Style.FILL
        val lamps = listOf("#E5483A", "#F0A91B", "#3BB273")
        for ((index, lamp) in lamps.withIndex()) {
            paint.color = Color.parseColor(lamp)
            canvas.drawCircle(rect.centerX(), rect.top + dp(9f) + index * dp(10f), dp(3.8f), paint)
        }
        return bitmap
    }

    /**
     * The stop's house number on the lit building: a small green pill
     * with a white edge, the same on the day and the night map.
     */
    fun doorBadge(label: String): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp(16f)
        paint.textAlign = Paint.Align.CENTER
        val width = max(dp(34f), paint.measureText(label) + dp(16f))
        val height = dp(26f)
        val bitmap = Bitmap.createBitmap((width + dp(6f)).toInt(), (height + dp(6f)).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val rect = RectF(dp(3f), dp(3f), dp(3f) + width, dp(3f) + height)
        paint.color = GREEN
        canvas.drawRoundRect(rect, height / 2, height / 2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2f)
        paint.color = Color.WHITE
        canvas.drawRoundRect(rect, height / 2, height / 2, paint)
        paint.style = Paint.Style.FILL
        canvas.drawText(label, rect.centerX(), rect.centerY() - (paint.descent() + paint.ascent()) / 2, paint)
        return bitmap
    }

    /** A green callout with the house number, pointing down at the stop. */
    fun door(label: String): Bitmap {
        val text = label.ifEmpty { "Stop" }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = dp(20f)
        paint.textAlign = Paint.Align.CENTER
        val textWidth = paint.measureText(text)
        val bubbleWidth = max(dp(52f), textWidth + dp(24f))
        val bubbleHeight = dp(40f)
        val pointer = dp(9f)
        val bitmap = Bitmap.createBitmap(
            (bubbleWidth + dp(4f)).toInt(),
            (bubbleHeight + pointer + dp(4f)).toInt(),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        val rect = RectF(dp(2f), dp(2f), dp(2f) + bubbleWidth, dp(2f) + bubbleHeight)
        paint.color = GREEN
        canvas.drawRoundRect(rect, dp(12f), dp(12f), paint)
        val tip = Path().apply {
            moveTo(rect.centerX() - pointer, rect.bottom - 1)
            lineTo(rect.centerX(), rect.bottom + pointer)
            lineTo(rect.centerX() + pointer, rect.bottom - 1)
            close()
        }
        canvas.drawPath(tip, paint)
        paint.color = Color.WHITE
        canvas.drawText(text, rect.centerX(), rect.centerY() - (paint.descent() + paint.ascent()) / 2, paint)
        return bitmap
    }

    /**
     * A dark disc with a white ring; [pointing] adds a white arrow, tip
     * up, to be turned towards the stop.
     */
    fun destinationPin(pointing: Boolean): Bitmap {
        val u = density
        val diameter = 40f * u
        val size = (diameter + 4f * u).toInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val c = size / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = TIP
        canvas.drawCircle(c, c, diameter / 2f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f * u
        paint.color = Color.WHITE
        canvas.drawCircle(c, c, diameter / 2f - 1.5f * u, paint)
        paint.style = Paint.Style.FILL
        if (!pointing) {
            canvas.drawCircle(c, c, 5f * u, paint)
            return bitmap
        }
        val arrow = Path().apply {
            moveTo(c, c - 13f * u)
            lineTo(c + 10f * u, c - u)
            lineTo(c + 3.5f * u, c - u)
            lineTo(c + 3.5f * u, c + 12f * u)
            lineTo(c - 3.5f * u, c + 12f * u)
            lineTo(c - 3.5f * u, c - u)
            lineTo(c - 10f * u, c - u)
            close()
        }
        canvas.drawPath(arrow, paint)
        return bitmap
    }
}
