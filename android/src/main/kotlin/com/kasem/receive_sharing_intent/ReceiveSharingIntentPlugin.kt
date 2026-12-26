package com.kasem.receive_sharing_intent

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
import android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import io.flutter.plugin.common.PluginRegistry.NewIntentListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLConnection
import java.util.concurrent.Executors

private const val MESSAGES_CHANNEL = "receive_sharing_intent/messages"
private const val EVENTS_CHANNEL_MEDIA = "receive_sharing_intent/events-media"
private const val EVENTS_CHANNEL_TEXT = "receive_sharing_intent/events-text"
private const val ERROR_UNREADABLE = "unreadable_media"
private val stagingWorker = Executors.newSingleThreadExecutor()
private val cleanupWorker = Executors.newSingleThreadExecutor()
private const val STATE_INITIAL_HANDLED = "receive_sharing_intent.initial_handled"

class ReceiveSharingIntentPlugin : FlutterPlugin, ActivityAware, MethodCallHandler,
        EventChannel.StreamHandler, NewIntentListener,
        ActivityPluginBinding.OnSaveInstanceStateListener {

    // Only this state machine touches Flutter results/sinks, on the main thread.
    private class Initial {
        var batch: JSONArray? = null
        var pending = true
        var delivered = false
        val waiting = mutableListOf<Result>()
    }

    private val main = Handler(Looper.getMainLooper())
    private var engineEpoch = 0
    private var initial: Initial? = null
    private class Delivery(val initial: Initial?) { var cancelled = false }
    private var attachmentDelivery: Delivery? = null
    private var initialRequested = false
    private val warm = ArrayDeque<JSONArray>()
    private var eventSinkMedia: EventChannel.EventSink? = null
    private var binding: ActivityPluginBinding? = null
    private var lastActivityIntent: Intent? = null
    private lateinit var applicationContext: Context
    private lateinit var methods: MethodChannel
    private lateinit var mediaEvents: EventChannel
    private lateinit var textEvents: EventChannel

    private fun setupCallbackChannels(binaryMessenger: BinaryMessenger) {
        methods = MethodChannel(binaryMessenger, MESSAGES_CHANNEL)
        methods.setMethodCallHandler(this)
        mediaEvents = EventChannel(binaryMessenger, EVENTS_CHANNEL_MEDIA)
        mediaEvents.setStreamHandler(this)
        textEvents = EventChannel(binaryMessenger, EVENTS_CHANNEL_TEXT)
        textEvents.setStreamHandler(this)
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        applicationContext = binding.applicationContext
        setupCallbackChannels(binding.binaryMessenger)
        val context = applicationContext
        stagingWorker.execute {
            try {
                ShareStaging.open(context)
            } catch (error: Exception) {
                Log.w("ReceiveSharingIntent", "Could not sweep share staging", error)
            }
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        engineEpoch++
        clearInitial()
        for (batch in warm) discard(batch)
        warm.clear()
        eventSinkMedia = null
        initialRequested = false
        lastActivityIntent = null
        attachmentDelivery = null
        methods.setMethodCallHandler(null)
        mediaEvents.setStreamHandler(null)
        textEvents.setStreamHandler(null)
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        eventSinkMedia = events
        flushWarm()
    }

    override fun onCancel(arguments: Any?) {
        eventSinkMedia = null
    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        when (call.method) {
            "getInitialMedia" -> {
                initialRequested = true
                val slot = initial
                when {
                    slot == null -> result.success(null)
                    slot.pending -> slot.waiting.add(result)
                    else -> deliverInitial(slot, result)
                }
            }
            "reset" -> {
                clearInitial()
                result.success(null)
            }
            "releaseStaging" -> {
                val context = applicationContext
                val paths = (call.arguments as? List<*>)?.filterIsInstance<String>().orEmpty()
                val epoch = engineEpoch
                cleanupWorker.execute {
                    try {
                        ShareStaging.open(context).release(paths)
                        main.post { if (epoch == engineEpoch) result.success(null) }
                    } catch (error: Exception) {
                        main.post { if (epoch == engineEpoch) result.error("staging_cleanup", error.message, null) }
                    }
                }
            }
            else -> result.notImplemented()
        }
    }

    private fun clearInitial() {
        val slot = initial ?: return
        initial = null
        slot.waiting.forEach { it.success(null) }
        slot.waiting.clear()
        if (!slot.delivered) slot.batch?.let(::discard)
    }

    private fun deliverInitial(slot: Initial, result: Result) {
        slot.delivered = true
        val batch = slot.batch
        if (batch == null || batch.length() == 0) {
            result.error(ERROR_UNREADABLE, "Could not read the shared media", null)
        } else {
            result.success(batch.toString())
        }
    }

    private fun discard(batch: JSONArray) {
        val paths = (0 until batch.length()).mapNotNull { index ->
            batch.getJSONObject(index).takeIf { it.optBoolean("staged") }?.optString("path")
        }
        if (paths.isEmpty()) return
        val context = applicationContext
        cleanupWorker.execute {
            try {
                ShareStaging.open(context).release(paths)
            } catch (error: Exception) {
                Log.w("ReceiveSharingIntent", "Could not discard abandoned share", error)
            }
        }
    }

    private fun flushWarm() {
        val sink = eventSinkMedia ?: return
        while (warm.isNotEmpty()) sink.success(warm.removeFirst().toString())
    }

    private fun enqueue(intent: Intent, cold: Boolean): Delivery? {
        val typedShare = intent.type != null && (intent.action == Intent.ACTION_VIEW ||
            intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE)
        if (!typedShare && intent.action != Intent.ACTION_VIEW) return null
        val slot = if (cold) Initial().also { initial = it } else null
        val delivery = Delivery(slot)
        val epoch = engineEpoch
        val context = applicationContext
        val input = Intent(intent)
        // Activity restore runs after attach in onCreate. Give it a chance to
        // reject a replay before a worker opens provider streams.
        main.post {
            if (epoch != engineEpoch || delivery.cancelled || (slot != null && initial !== slot)) return@post
            stagingWorker.execute {
                val batch = try {
                    if (typedShare) getMediaUris(context, input) else JSONArray(listOf(JSONObject()
                        .put("path", input.dataString ?: "")
                        .put("type", MediaType.URL.value)))
                } catch (error: Exception) {
                    Log.w("ReceiveSharingIntent", "Could not read share", error)
                    JSONArray()
                }
                main.post {
                    if (epoch != engineEpoch || delivery.cancelled || (slot != null && initial !== slot)) {
                        discard(batch)
                    } else if (slot != null) {
                        slot.batch = batch
                        slot.pending = false
                        slot.waiting.forEach { deliverInitial(slot, it) }
                        slot.waiting.clear()
                    } else {
                        warm.addLast(batch)
                        flushWarm()
                    }
                }
            }
        }
        return delivery
    }

    private fun getMediaUris(context: Context, intent: Intent): JSONArray {
        val limits = ShareLimits(context)
        val items = when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(toJsonObject(context, intent.data, null, intent.type, limits))
            Intent.ACTION_SEND -> listOfNotNull(toJsonObject(context,
                intent.parcelable<Uri>(Intent.EXTRA_STREAM), intent.getStringExtra(Intent.EXTRA_TEXT),
                intent.type, limits))
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = intent.parcelableArrayList<Uri>(Intent.EXTRA_STREAM).orEmpty()
                val mimeTypes = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
                uris.mapIndexedNotNull { index, uri ->
                    toJsonObject(context, uri, null, mimeTypes?.getOrNull(index) ?: intent.type, limits)
                }
            }
            else -> emptyList()
        }
        // Preserve unreadable_media when an entire batch could not be read.
        return JSONArray(items.takeIf { batch -> batch.any { it.optString("path").isNotEmpty() ||
            it.has("oversized") } }.orEmpty())
    }

    private fun toJsonObject(context: Context, uri: Uri?, text: String?, mimeType: String?, limits: ShareLimits): JSONObject? {
        val source = try {
            when (uri?.scheme?.lowercase(java.util.Locale.ROOT)) {
                "content" -> ShareStaging.open(context).copy(context, uri, mimeType, limits)
                "file", null -> SharedSource(uri?.path, mimeType)
                else -> SharedSource(null, mimeType)
            }
        } catch (error: Exception) {
            Log.w("ReceiveSharingIntent", "Could not read shared item", error)
            SharedSource(null, mimeType)
        }
        val path = source.path
        val mType = source.mime ?: path?.let { URLConnection.guessContentTypeFromName(path) }
        val type = MediaType.fromMimeType(mType)
        // Thumbnail/duration are optional. MediaMetadataRetriever.setDataSource can
        // throw (e.g. "setDataSource failed: status = 0xFFFFFFEA") for videos it
        // cannot read; that must not abort the share. Fall back to a null thumbnail.
        val (thumbnail, duration) = try {
            path?.let { getThumbnailAndDuration(context, path, type, source.staged) } ?: Pair(null, null)
        } catch (e: Exception) {
            Log.w("ReceiveSharingIntent", "getThumbnailAndDuration failed: $e")
            Pair<String?, Long?>(null, null)
        }
        if (path == null && text == null && !limits.reportItemFailures) return null
        return JSONObject()
                .put("path", path ?: (if (source.oversized == null) text else null) ?: "")
                .put("staged", source.staged)
                .put("oversized", source.oversized)
                .put("type", type.value)
                .put("mimeType", mType)
                .put("thumbnail", thumbnail)
                .put("duration", duration)
    }

    // Get video thumbnail and duration.
    private fun getThumbnailAndDuration(context: Context, path: String, type: MediaType, staged: Boolean): Pair<String?, Long?> {
        if (type != MediaType.VIDEO) return Pair(null, null) // get thumbnail and duration for video only
        val retriever = MediaMetadataRetriever()
        val (bitmap, duration) = try {
            retriever.setDataSource(path)
            Pair(retriever.getScaledFrameAtTime(-1, OPTION_CLOSEST_SYNC, 360, 360),
                retriever.extractMetadata(METADATA_KEY_DURATION)?.toLongOrNull())
        } finally {
            retriever.release()
        }
        if (bitmap == null) return Pair(null, null)
        val targetFile = File(if (staged) File(path).parentFile else context.cacheDir,
            "thumbnail-${java.util.UUID.randomUUID()}.png")
        try {
            FileOutputStream(targetFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        } catch (error: Exception) {
            targetFile.delete()
            throw error
        } finally {
            bitmap.recycle()
        }
        return Pair(targetFile.path, duration)
    }

    enum class MediaType(val value: String) {
        IMAGE("image"), VIDEO("video"), TEXT("text"), FILE("file"), URL("url");

        companion object {
            fun fromMimeType(mimeType: String?): MediaType {
                return when {
                    mimeType?.startsWith("image") == true -> IMAGE
                    mimeType?.startsWith("video") == true -> VIDEO
                    mimeType?.startsWith("text") == true -> TEXT
                    else -> FILE
                }
            }
        }
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        attach(binding)
        val intent = binding.activity.intent
        // Opening a finished task from Recents repeats its first intent.
        if (lastActivityIntent !== intent && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            attachmentDelivery = enqueue(intent, !initialRequested && initial == null)
        }
        lastActivityIntent = intent
    }

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnNewIntentListener(this)
        binding.addOnSaveStateListener(this)
    }

    private fun detach() {
        binding?.removeOnNewIntentListener(this)
        binding?.removeOnSaveStateListener(this)
        binding = null
    }

    override fun onSaveInstanceState(bundle: Bundle) {
        bundle.putBoolean(STATE_INITIAL_HANDLED, initial == null)
    }

    // When Android recreates an activity that it destroyed, for example after it
    // killed the process, the activity gets its first intent again. This runs
    // after onAttachedToActivity and before Dart starts.
    override fun onRestoreInstanceState(bundle: Bundle?) {
        val delivery = attachmentDelivery
        if (delivery != null && bundle?.getBoolean(STATE_INITIAL_HANDLED) == true) {
            delivery.cancelled = true
            if (delivery.initial != null && initial === delivery.initial) clearInitial()
        }
        attachmentDelivery = null
    }

    override fun onDetachedFromActivityForConfigChanges() {
        detach()
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        attach(binding)
    }

    override fun onDetachedFromActivity() {
        detach()
    }

    override fun onNewIntent(intent: Intent): Boolean {
        // A new Activity can receive its share via onNewIntent before Dart starts.
        // Never replace a pending initial share; later batches queue for the stream.
        enqueue(intent, eventSinkMedia == null && !initialRequested && initial == null)
        return false
    }

    inline fun <reified T : Parcelable> Intent.parcelable(key: String): T? = when {
        Build.VERSION.SDK_INT >= 33 -> getParcelableExtra(key, T::class.java)
        else -> @Suppress("DEPRECATION") getParcelableExtra(key) as? T
    }

    inline fun <reified T : Parcelable> Intent.parcelableArrayList(key: String): ArrayList<T>? = when {
        Build.VERSION.SDK_INT >= 33 -> getParcelableArrayListExtra(key, T::class.java)
        else -> @Suppress("DEPRECATION") getParcelableArrayListExtra(key)
    }
}
