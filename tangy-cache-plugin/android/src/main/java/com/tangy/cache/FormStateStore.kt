package com.tangy.cache

import android.content.Context
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.security.MessageDigest

/** Shared log tag, so every file in the plugin logs under one name. */
private const val TAG = "TangyCache"

/**
 * A half-finished survey response, kept on this device.
 *
 * One file per (form, user) key, written atomically (`.tmp` + rename) so a save that is
 * interrupted by the app being killed leaves the previous document intact instead of a
 * truncated one. The key is hashed for the filename: it contains the user's scope, which
 * has no business being visible in a directory listing.
 *
 * Deliberately not backed by SharedPreferences or a database - a document is a few KB of
 * JSON, replaced wholesale on every save, and files are the only store that needs no
 * schema migration when the player changes the document shape (the player validates the
 * document it reads).
 */
object FormStateStore {

    const val DIR = "tangy-form-state"

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, DIR).apply { if (!exists()) mkdirs() }

    private fun fileFor(ctx: Context, key: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
        return File(dir(ctx), digest.joinToString("") { "%02x".format(it) } + ".json")
    }

    /** The stored document, or null when this device has none for that key. */
    fun read(ctx: Context, key: String): String? {
        val file = fileFor(ctx, key)
        if (!file.exists()) return null
        return try {
            file.readText()
        } catch (e: Exception) {
            Log.w(TAG, "Could not read form state: ${e.message}")
            null
        }
    }

    /** True once the document is durable on disk. */
    fun write(ctx: Context, key: String, body: String): Boolean {
        val target = fileFor(ctx, key)
        return try {
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(body)
            if (target.exists() && !target.delete()) {
                Log.w(TAG, "Could not replace previous form state: ${target.name}")
            }
            tmp.renameTo(target)
        } catch (e: Exception) {
            Log.e(TAG, "Could not write form state", e)
            false
        }
    }

    fun delete(ctx: Context, key: String): Boolean = fileFor(ctx, key).delete()
}

/**
 * The xAPI coordinates of a state document, as the player passes them across the bridge.
 *
 * They are only used to *mirror* a save to a lesson endpoint: the document itself is
 * always stored here, because RESPECT's xAPI-over-IPC service has no state resource to
 * relay through (`XapiResource` exposes statements, agents and activities).
 */
data class FormStateHint(
    val endpoint: String = "",
    val auth: String = "",
    val ipcPackage: String = "",
    val stateId: String = "",
    val activityId: String = "",
    val agent: String = "",
    val registration: String = ""
) {
    /** Nothing to mirror to unless the launch named an http(s) endpoint and an actor. */
    fun canMirror(): Boolean =
        endpoint.startsWith("http") && activityId.isNotBlank() && agent.isNotBlank() && stateId.isNotBlank()

    companion object {
        /**
         * Parsed field by field rather than by deserialising into the data class: Gson
         * would happily leave a missing JSON key as null inside a non-null Kotlin String.
         */
        fun parse(json: String?): FormStateHint {
            if (json.isNullOrBlank()) return FormStateHint()
            return try {
                val obj: JsonObject = JsonParser.parseString(json).asJsonObject
                fun str(name: String): String {
                    val element = obj.get(name) ?: return ""
                    return if (element.isJsonNull) "" else element.asString
                }
                FormStateHint(
                    endpoint = str("endpoint"),
                    auth = str("auth"),
                    ipcPackage = str("ipcPackage"),
                    stateId = str("stateId"),
                    activityId = str("activityId"),
                    agent = str("agent"),
                    registration = str("registration")
                )
            } catch (e: Exception) {
                Log.w(TAG, "Could not parse form state hint: ${e.message}")
                FormStateHint()
            }
        }
    }
}
