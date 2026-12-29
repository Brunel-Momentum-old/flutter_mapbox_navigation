package com.eopeter.fluttermapboxnavigation.trip

import android.content.Context
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * The shared trip on the Dart side (`MapBoxTrip`). One for each engine,
 * all on the same trip.
 */
internal class TripChannel(
    private val context: Context,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private val methods = MethodChannel(messenger, "flutter_mapbox_navigation/trip")
    private val events = EventChannel(messenger, "flutter_mapbox_navigation/trip/events")
    private var sink: EventChannel.EventSink? = null

    val isListening get() = sink != null

    init {
        methods.setMethodCallHandler(this)
        events.setStreamHandler(this)
        TripSession.watchNavigator()
        TripSession.add(this)
    }

    /** The engine goes. The trip carries on. */
    fun close() {
        TripSession.remove(this)
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        sink = null
    }

    fun send(json: String) {
        sink?.success(json)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val arguments = call.arguments as? Map<*, *>
        when (call.method) {
            "isSupported" -> result.success(true)
            "start" -> {
                val request = TripRequest.from(arguments)
                if (request == null) {
                    result.error("invalid_request", "The stops could not be read", null)
                    return
                }
                TripSession.start(context, request) { error ->
                    if (error == null) result.success(TripSession.status)
                    else result.error(error.code, error.message, null)
                }
            }
            "status" -> result.success(TripSession.status)
            "end" -> {
                val hadTrip = TripSession.isGuiding || TripSession.state == TripSession.State.BUILDING
                TripSession.end()
                result.success(hadTrip)
            }
            "acceptFasterRoute" -> TripSession.acceptFasterRoute { result.success(it) }
            "declineFasterRoute" -> {
                TripSession.declineFasterRoute()
                result.success(null)
            }
            "setMuted" -> {
                TripSession.setMuted(arguments?.get("muted") as? Boolean ?: false)
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        sink = events
    }

    override fun onCancel(arguments: Any?) {
        sink = null
    }
}
