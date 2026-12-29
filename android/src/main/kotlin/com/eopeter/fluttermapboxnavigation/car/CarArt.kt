package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.eopeter.fluttermapboxnavigation.MapArt
import com.mapbox.maps.plugin.logo.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** The pictures only the car's map has. The rest are in [MapArt]. */
internal class CarArt(private val context: Context) {
    private val shared = MapArt(context)

    private fun dp(value: Float) = shared.dp(value)

    private fun paint(size: Float, face: Typeface = Typeface.DEFAULT_BOLD) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = face
        textSize = dp(size)
        textAlign = Paint.Align.CENTER
    }

    private fun Canvas.centred(text: String, x: Float, y: Float, paint: Paint) =
        drawText(text, x, y - (paint.descent() + paint.ascent()) / 2, paint)

    /**
     * The posted limit, as the sign on the road: white, black edge, the
     * number large. Red once the driver is over it.
     */
    fun speedSign(limit: SpeedLimit, over: Boolean): Bitmap {
        val fill = if (over) STOP_RED else Color.WHITE
        val ink = if (over) Color.WHITE else Color.BLACK
        val word = paint(8.5f)
        val number = paint(26f, Typeface.create("sans-serif-black", Typeface.NORMAL))
        val unit = paint(10f)
        val value = "${limit.value}"
        val width = max(dp(50f), max(word.measureText(WORD), number.measureText(value)) + dp(12f))
        val height = dp(56f)
        val bitmap = Bitmap.createBitmap(width.toInt(), height.toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // A thin edge of the fill outside the line keeps the sign off a
        // dark map.
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
        canvas.drawRoundRect(RectF(0f, 0f, width, height), dp(8f), dp(8f), rim)
        rim.color = ink
        rim.style = Paint.Style.STROKE
        rim.strokeWidth = dp(2f)
        val inset = dp(2.5f)
        canvas.drawRoundRect(RectF(inset, inset, width - inset, height - inset), dp(6f), dp(6f), rim)
        for (text in listOf(word, number, unit)) text.color = ink
        canvas.centred(WORD, width / 2, dp(11.5f), word)
        canvas.centred(value, width / 2, dp(28f), number)
        canvas.centred(if (limit.metric) "km/h" else "mph", width / 2, dp(45.5f), unit)
        return bitmap
    }

    /**
     * The map maker's name and who made the map's data, on one line where
     * there is [room] for it, in pixels. They must stay on the map.
     */
    fun mapMaker(night: Boolean, room: Int): Bitmap {
        val logo = BitmapFactory.decodeResource(context.resources, R.drawable.mapbox_logo_icon)
        val text = paint(10f, Typeface.create("sans-serif-medium", Typeface.NORMAL))
        val logoHeight = dp(20f)
        val logoWidth = logo.width * logoHeight / logo.height
        val textWidth = text.measureText(DATA) + dp(4f)
        val oneLine = logoWidth + dp(5f) + textWidth <= room
        val width = if (oneLine) logoWidth + dp(5f) + textWidth else max(logoWidth, textWidth)
        val height = if (oneLine) logoHeight else logoHeight + dp(15f)
        val bitmap = Bitmap.createBitmap(width.toInt(), height.toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val logoLeft = if (oneLine) 0f else width - logoWidth
        canvas.drawBitmap(
            logo, null, RectF(logoLeft, 0f, logoLeft + logoWidth, logoHeight), Paint(Paint.FILTER_BITMAP_FLAG),
        )
        val x = width - textWidth / 2
        val y = if (oneLine) logoHeight / 2 else logoHeight + dp(8f)
        text.style = Paint.Style.STROKE
        text.strokeWidth = dp(2.5f)
        text.strokeJoin = Paint.Join.ROUND
        text.color = if (night) MapArt.TIP else Color.WHITE
        canvas.centred(DATA, x, y, text)
        text.style = Paint.Style.FILL
        text.color = if (night) Color.WHITE else MapArt.INK
        canvas.centred(DATA, x, y, text)
        return bitmap
    }

    /** The next one is larger and green, a finished one grey. */
    fun stop(number: Int, state: String): Bitmap {
        val next = state == CarStops.NEXT
        val side = if (next) 34f else 26f
        val bitmap = Bitmap.createBitmap(dp(side).toInt(), dp(side).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val middle = bitmap.width / 2f
        val disc = Paint(Paint.ANTI_ALIAS_FLAG)
        disc.color = when (state) {
            CarStops.NEXT -> MapArt.GREEN
            CarStops.DONE -> MapArt.LEFT_ROUTE
            else -> MapArt.INK
        }
        val reach = middle - dp(1.5f)
        canvas.drawCircle(middle, middle, reach, disc)
        disc.style = Paint.Style.STROKE
        disc.strokeWidth = dp(2.5f)
        disc.color = Color.WHITE
        canvas.drawCircle(middle, middle, reach, disc)
        val text = paint(side * if (number > 99) 0.38f else 0.5f)
        text.color = Color.WHITE
        canvas.centred("$number", middle, middle, text)
        return bitmap
    }

    fun stopSign(): Bitmap {
        val side = dp(40f)
        val bitmap = Bitmap.createBitmap(side.toInt(), side.toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val middle = side / 2
        val reach = middle - dp(1.5f)
        val edge = Path()
        for (corner in 0 until 8) {
            val angle = (corner + 0.5) * PI / 4
            val x = middle + reach * cos(angle).toFloat()
            val y = middle + reach * sin(angle).toFloat()
            if (corner == 0) edge.moveTo(x, y) else edge.lineTo(x, y)
        }
        edge.close()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = STOP_RED
        canvas.drawPath(edge, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2.5f)
        paint.color = Color.WHITE
        canvas.drawPath(edge, paint)
        val text = paint(11.5f)
        text.color = Color.WHITE
        text.textSize = min(text.textSize, text.textSize * dp(30f) / text.measureText("STOP"))
        canvas.centred("STOP", middle, middle, text)
        return bitmap
    }

    private companion object {
        val STOP_RED = Color.parseColor("#C62828")
        const val WORD = "MAXIMUM"
        const val DATA = "© Mapbox © OpenStreetMap"
    }
}
