package de.evnav.spring

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

class RouteMapView(context: Context) : View(context) {
    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(70, 90, 110)
        strokeWidth = dp(4)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val markerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = dp(2)
        style = Paint.Style.STROKE
    }
    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 128, 64)
        style = Paint.Style.FILL
    }
    private val destinationPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(190, 45, 45)
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.DKGRAY
        textSize = dp(14)
        textAlign = Paint.Align.LEFT
    }
    private val markerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(11)
        textAlign = Paint.Align.CENTER
    }

    private var routeCoordinates: List<GeoPoint> = emptyList()
    private var stations: List<PlannedChargingStop> = emptyList()

    init {
        setBackgroundColor(Color.rgb(248, 250, 252))
        minimumHeight = dp(240).toInt()
    }

    fun updateRoute(coordinates: List<GeoPoint>, stations: List<PlannedChargingStop>) {
        routeCoordinates = coordinates
        this.stations = stations
        invalidate()
    }

    fun clear() {
        routeCoordinates = emptyList()
        stations = emptyList()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dp(320).toInt(), widthMeasureSpec),
            resolveSize(dp(240).toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (routeCoordinates.size < 2) {
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(
                "Routenvisualisierung nach der Listensuche",
                width / 2f,
                height / 2f,
                labelPaint
            )
            return
        }

        val allPoints = routeCoordinates + stations.map { it.location }
        val minLatitude = allPoints.minOf { it.latitude }
        val maxLatitude = allPoints.maxOf { it.latitude }
        val minLongitude = allPoints.minOf { it.longitude }
        val meanLatitude = Math.toRadians((minLatitude + maxLatitude) / 2.0)
        val longitudeFactor = 111.32 * cos(meanLatitude)
        val latitudeFactor = 110.57
        val maxX = allPoints.maxOf { (it.longitude - minLongitude) * longitudeFactor }.toFloat()
        val maxY = allPoints.maxOf { (maxLatitude - it.latitude) * latitudeFactor }.toFloat()
        if (maxX <= 0.001f && maxY <= 0.001f) return

        val sidePadding = dp(24)
        val topPadding = dp(42)
        val bottomPadding = dp(26)
        val availableWidth = (width - 2 * sidePadding).coerceAtLeast(1f)
        val availableHeight = (height - topPadding - bottomPadding).coerceAtLeast(1f)
        val scale = min(
            availableWidth / max(maxX, 0.001f),
            availableHeight / max(maxY, 0.001f)
        )
        val offsetX = sidePadding + (availableWidth - maxX * scale) / 2
        val offsetY = topPadding + (availableHeight - maxY * scale) / 2

        fun screen(point: GeoPoint): ScreenPoint {
            val x = offsetX + ((point.longitude - minLongitude) * longitudeFactor).toFloat() * scale
            val y = offsetY + ((maxLatitude - point.latitude) * latitudeFactor).toFloat() * scale
            return ScreenPoint(x, y)
        }

        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.color = Color.DKGRAY
        canvas.drawText("Routenübersicht – Nummer = Listeneintrag", sidePadding, dp(20), labelPaint)

        val path = Path()
        routeCoordinates.forEachIndexed { index, coordinate ->
            val point = screen(coordinate)
            if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
        }
        canvas.drawPath(path, routePaint)

        val start = screen(routeCoordinates.first())
        val destination = screen(routeCoordinates.last())
        canvas.drawCircle(start.x, start.y, dp(7), startPaint)
        canvas.drawCircle(destination.x, destination.y, dp(7), destinationPaint)

        stations.forEachIndexed { index, station ->
            val point = screen(station.location)
            markerPaint.color = when {
                station.isJet && station.isLidl -> Color.rgb(125, 55, 140)
                station.isJet -> Color.rgb(0, 91, 171)
                else -> Color.rgb(255, 221, 0)
            }
            canvas.drawCircle(point.x, point.y, dp(12), markerPaint)
            canvas.drawCircle(point.x, point.y, dp(12), markerStrokePaint)
            markerTextPaint.color = if (station.isLidl && !station.isJet) {
                Color.rgb(0, 70, 140)
            } else {
                Color.WHITE
            }
            canvas.drawText((index + 1).toString(), point.x, point.y + dp(4), markerTextPaint)
        }

        labelPaint.color = Color.DKGRAY
        canvas.drawText("JET = blau | LIDL = gelb", sidePadding, height - dp(7), labelPaint)
    }

    private fun dp(value: Number): Float = value.toFloat() * resources.displayMetrics.density

    private data class ScreenPoint(val x: Float, val y: Float)
}
