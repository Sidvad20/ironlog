package com.ironlog.scale.drive

import android.app.PendingIntent
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.ironlog.scale.body.Measurement
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The link between the scale and Iron Log.
 *
 * A weigh-in becomes Iron Log's key "bw-YYYY-MM-DD" with {kg, bmi, fat, muscle, water, bone, visceral,
 * protein, lbm, bmr, age, obesity}, the same fields Iron Log's screenshot reader fills in.
 *
 * Iron Log's Google Drive sync runs inside the app's WebView, where Google blocks its sign-in pop-up, so the
 * app fetches the Drive token natively here. Drive's app-data folder is only shared between clients of one
 * Google Cloud project, so the app needs an Android OAuth client in the project of Iron Log's web client ID.
 */
object IronLog {
    const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"

    sealed interface Auth {
        data class Token(val token: String) : Auth
        data class NeedsConsent(val intent: PendingIntent) : Auth
    }

    suspend fun authorize(context: Context): Auth {
        val req = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()
        val result: AuthorizationResult = suspendCancellableCoroutine { cont ->
            Identity.getAuthorizationClient(context).authorize(req)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        val pi = result.pendingIntent
        if (result.hasResolution() && pi != null) return Auth.NeedsConsent(pi)
        val token = result.accessToken ?: throw IllegalStateException("Google did not return an access token.")
        return Auth.Token(token)
    }

    fun key(m: Measurement, zone: ZoneId = ZoneId.systemDefault()): String =
        "bw-" + Instant.ofEpochMilli(m.timeMs).atZone(zone).toLocalDate().toString()

    /** The values Iron Log shows for a weigh-in, rounded the way it shows them. */
    fun record(m: Measurement): JSONObject = JSONObject().apply {
        put("kg", m.weightKg)
        m.bmi?.let { put("bmi", it) }
        m.fatPct?.let { put("fat", it) }
        m.musclePct?.let { put("muscle", it) }
        m.visceral?.let { put("visceral", it) }
        m.waterPct?.let { put("water", it) }
        m.proteinPct?.let { put("protein", it) }
        m.boneKg?.let { put("bone", it) }
        m.leanKg?.let { put("lbm", it) }
        m.bmrKcal?.let { put("bmr", it.toLong()) }
        m.obesityPct?.let { put("obesity", it) }
        m.bodyAge?.let { put("age", it) }
    }

    /** What the app hands to Iron Log's window.__scale: {d: "YYYY-MM-DD", v: {...}}. */
    fun entry(m: Measurement, zone: ZoneId = ZoneId.systemDefault()): JSONObject =
        JSONObject().put("d", key(m, zone).removePrefix("bw-")).put("v", record(m))

    fun clearToken(context: Context, token: String) {
        runCatching {
            Identity.getAuthorizationClient(context).clearToken(
                com.google.android.gms.auth.api.identity.ClearTokenRequest.builder().setToken(token).build()
            )
        }
    }
}
