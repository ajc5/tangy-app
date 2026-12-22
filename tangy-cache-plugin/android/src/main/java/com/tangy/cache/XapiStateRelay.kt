package com.tangy.cache

import android.content.Context
import android.util.Log
import io.ktor.http.Url
import io.ktor.util.date.GMTDate
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import world.respect.lib.dataloadstate.DataReadyState
import world.respect.lib.xapi.model.XapiAgent
import world.respect.lib.xapi.model.XapiDocument
import world.respect.lib.xapi.model.XapiDocumentByteArrayImpl
import world.respect.lib.xapi.resources.XapiResource
import world.respect.lib.xapi.resources.XapiStateResource
import world.respect.xapi.ipc.client.XapiIpcClientBuilder
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Partial form state over RESPECT's xAPI-over-IPC service.
 *
 * The launcher owns the school's LRS and, from version 1.0.50, exposes the xAPI **state**
 * resource over the same Binder service that already carries statements
 * (`XapiResource.state` / `XapiStateResourceIpcClient`). That is what makes an app-launched
 * lesson able to save a half-finished response *in the launcher*, offline: the hop to the
 * launcher is a local Binder call, and the launcher owns the retry to the LRS.
 *
 * Requires a 1.0.50+ launcher. Against an older launcher the request fails; the caller keeps
 * the device copy, which remains the restore source either way.
 */
object XapiStateRelay {

    private const val TAG = "TangyCache"

    /** MIME type of the state document, as the xAPI spec expects for JSON documents. */
    private const val DOCUMENT_TYPE = "application/json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    /** A client bound to [FormStateHint.ipcPackage], or null when the launch named no launcher. */
    private fun client(ctx: Context, hint: FormStateHint): XapiResource? {
        if (hint.ipcPackage.isBlank() || hint.endpoint.isBlank()) return null
        return try {
            XapiIpcClientBuilder(ctx, Url(hint.endpoint).toString())
                .setJson(json)
                .setIpcServicePackageName(hint.ipcPackage)
                .setAuth(hint.auth)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "xAPI state: could not build the IPC client: ${e.message}")
            null
        }
    }

    /**
     * Address one state document: the activity and actor come from the launch, the state id is
     * Tangerine's fixed document name, and the registration - when the launch carried one - is
     * part of the key exactly as the launcher received it.
     */
    @OptIn(ExperimentalUuidApi::class)
    private fun params(hint: FormStateHint): XapiStateResource.SingleDocumentParams? {
        val agent = try {
            json.decodeFromString(XapiAgent.serializer(), hint.agent)
        } catch (e: Exception) {
            Log.w(TAG, "xAPI state: the launch actor is not a usable xAPI agent: ${e.message}")
            return null
        }
        val registration = hint.registration.takeIf { it.isNotBlank() }?.let {
            try {
                Uuid.parse(it)
            } catch (e: Exception) {
                // A registration that is not a UUID cannot be part of a state key; leaving it
                // out keeps the document addressable instead of making every save fail.
                Log.w(TAG, "xAPI state: ignoring unusable registration '$it'")
                null
            }
        }
        return XapiStateResource.SingleDocumentParams(
            activityId = hint.activityId,
            agent = agent,
            registration = registration,
            stateId = hint.stateId,
        )
    }

    /** Write [body] to the launcher's state store. True when the launcher accepted it. */
    suspend fun put(ctx: Context, hint: FormStateHint, body: String): Boolean {
        val client = client(ctx, hint) ?: return false
        val stateParams = params(hint) ?: return false
        return try {
            val document: XapiDocument = XapiDocumentByteArrayImpl(
                type = DOCUMENT_TYPE,
                updated = GMTDate(),
                contents = body.toByteArray(Charsets.UTF_8),
            )
            client.state.put(stateParams, document)
            Log.i(TAG, "xAPI state: put ${hint.stateId} for ${hint.activityId} (${body.length} bytes)")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Older launcher, or the service is momentarily unavailable: the device copy is
            // still on disk, so this is a lost mirror, not lost answers.
            Log.w(TAG, "xAPI state: put failed: ${e.message}")
            false
        } finally {
            try { client.close() } catch (e: Exception) { /* already gone */ }
        }
    }

    /** The launcher's copy of the document as JSON, or null when it has none. */
    suspend fun get(ctx: Context, hint: FormStateHint): String? {
        val client = client(ctx, hint) ?: return null
        val stateParams = params(hint) ?: return null
        return try {
            val result = client.state.get(stateParams)
            if (result is DataReadyState) {
                val contents = result.data.contentsAsByteArray().toString(Charsets.UTF_8)
                Log.i(TAG, "xAPI state: get ${hint.stateId} for ${hint.activityId} (${contents.length} bytes)")
                contents
            } else {
                Log.i(TAG, "xAPI state: get ${hint.stateId} -> ${result::class.simpleName}")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "xAPI state: get failed: ${e.message}")
            null
        } finally {
            try { client.close() } catch (e: Exception) { /* already gone */ }
        }
    }
}
