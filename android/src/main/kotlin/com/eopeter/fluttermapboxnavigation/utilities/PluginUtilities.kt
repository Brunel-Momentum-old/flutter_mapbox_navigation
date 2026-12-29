package com.eopeter.fluttermapboxnavigation.utilities

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.eopeter.fluttermapboxnavigation.FlutterMapboxNavigationPlugin
import com.eopeter.fluttermapboxnavigation.models.MapBoxEvents
import com.eopeter.fluttermapboxnavigation.models.MapBoxRouteProgressEvent
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.Serializable
import java.util.*

class PluginUtilities {
    companion object {
        @JvmStatic
        fun getResourceFromContext(context: Context?, resName: String): String {
            if (context == null) {
                throw IllegalArgumentException("null context")
            }
            val stringRes = context.resources.getIdentifier(resName, "string", context.packageName)
            if (stringRes == 0) {
                throw IllegalArgumentException(
                    String.format(
                        "The 'R.string.%s' value it's not defined in your project's resources file.",
                        resName
                    )
                )
            }
            return context.getString(stringRes)
        }

        // Two kinds of listener, and an event belongs to one of them only.
        // The full-screen activity's go to whoever listens on the
        // plugin's own channel: the two functions without a sink. An
        // embedded view's go to the listener on that view's channel,
        // which the view passes in. They used to share one slot, filled
        // by whichever listened last and emptied by whichever cancelled
        // last, so closing one screen could silence the next.

        fun sendEvent(event: MapBoxRouteProgressEvent) {
            sendEvent(FlutterMapboxNavigationPlugin.eventSink, event)
        }

        fun sendEvent(sink: EventChannel.EventSink?, event: MapBoxRouteProgressEvent) {
            if (sink == null) return
            val dataString = event.toJson()
            val jsonString = "{" +
                    "  \"eventType\": \"${MapBoxEvents.PROGRESS_CHANGE.value}\"," +
                    "  \"data\": $dataString" +
                    "}"
            sink.success(jsonString)
        }

        fun sendEvent(event: MapBoxEvents, data: String = "") {
            sendEvent(FlutterMapboxNavigationPlugin.eventSink, event, data)
        }

        fun sendEvent(sink: EventChannel.EventSink?, event: MapBoxEvents, data: String = "") {
            sink?.success(encode(event, data))
        }

        fun encode(event: MapBoxEvents, data: String = ""): String {
            // Always emit valid JSON: raw-JSON events with no payload used to
            // produce `"data": }` (USER_OFF_ROUTE sends none), and string
            // payloads were not escaped (a quote in an instruction broke it).
            val isRawJson = MapBoxEvents.MILESTONE_EVENT == event || event == MapBoxEvents.USER_OFF_ROUTE || event == MapBoxEvents.ROUTE_BUILT || event == MapBoxEvents.ON_MAP_TAP || event == MapBoxEvents.NAV_STATE
            val dataJson = if (isRawJson) data.ifBlank { "{}" } else JSONObject.quote(data)
            return "{" +
                    "  \"eventType\": \"${event.value}\"," +
                    "  \"data\": $dataJson" +
                    "}"
        }

        fun getListOfStringById(key: String, call: MethodCall): ArrayList<String> {
            val logTypesList = arrayListOf<String>()
            call.argument<String>(key)?.let {
                it.split(",").forEach {
                    logTypesList.add(it)
                }
                return logTypesList
            }
            return arrayListOf()
        }

        fun getStringValueById(key: String, call: MethodCall): String {
            call.argument<String>(key)?.let {
                return it
            }
            return ""
        }

        fun getIntValueById(key: String, call: MethodCall): Int? {
            call.argument<Int>(key)?.let {
                return it
            }
            return null
        }

        fun getDoubleValueById(key: String, call: MethodCall): Double? {
            call.argument<Double>(key)?.let {
                return it
            }
            return null
        }

        fun getBoolValueById(key: String, call: MethodCall): Boolean {
            call.argument<Boolean>(key)?.let {
                return it
            }
            return false
        }

        fun getInputStreamValueById(key: String, call: MethodCall): InputStream? {
            call.argument<ByteArray>(key)?.let {
                return ByteArrayInputStream(it)
            }
            return null
        }


        fun getLocaleFromCode(locale: String): Locale {
            val locales: Array<Locale> = Locale.getAvailableLocales()

            val filtered = locales.filter {
                it.country.equals(locale, ignoreCase = true)
            }

            return if (filtered.isNotEmpty()) {
                filtered.first()
            } else {
                Locale.ENGLISH
            }
        }

        fun isNetworkAvailable(context: Context): Boolean {
            val connectivityManager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val nw = connectivityManager.activeNetwork ?: return false
                val actNw = connectivityManager.getNetworkCapabilities(nw) ?: return false
                return when {
                    actNw.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> true
                    actNw.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> true
                    // for other device how are able to connect with Ethernet
                    actNw.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> true
                    // for check internet over Bluetooth
                    actNw.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> true
                    else -> false
                }
            } else {
                val nwInfo = connectivityManager.activeNetworkInfo ?: return false
                return nwInfo.isConnected
            }
        }

        fun <T : Serializable?> getSerializable(
            activity: Activity,
            name: String,
            clazz: Class<T>
        ): T {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                activity.intent.getSerializableExtra(name, clazz)!!
            else
                activity.intent.getSerializableExtra(name) as T
        }
    }

}
