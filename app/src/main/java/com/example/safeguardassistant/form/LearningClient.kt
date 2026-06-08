package com.example.safeguardassistant.form

import android.content.Context
import com.example.safeguardassistant.AiClient
import com.example.safeguardassistant.AuthApi
import com.example.safeguardassistant.AuthStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

object LearningClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private const val MIN_CONFIDENCE = 0.86f

    data class TrainResult(
        val ok: Boolean,
        val version: String?,
        val coverage: Float,
    )

    data class EvalResult(
        val ok: Boolean,
        val accuracy: Float,
        val abstainRate: Float,
        val samples: Int,
    )

    fun recordDemonstration(context: Context, ex: DemonstrationExample): Boolean {
        val url = endpoint(context, "/learning/demo") ?: return false
        val body = JSONObject()
            .put("profile", ex.profile)
            .put("questionText", ex.questionText)
            .put("questionKey", ex.questionKey)
            .put("options", JSONArray(ex.options))
            .put("answer", ex.answer)
            .put("inputType", ex.inputType)
            .put("required", ex.required)
            .put("blockFingerprint", ex.blockFingerprint)
            .put("contextTokens", JSONArray(ex.contextTokens))
            .put("verified", ex.verified)
            .put("source", ex.source)
            .put("timestampMs", ex.timestampMs)
            .toString()
        val req = Request.Builder()
            .url(url)
            .applyAuth(context)
            .post(body.toRequestBody(jsonMediaType))
            .build()
        return runCatching {
            AiClient.client().newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun predictAnswer(
        context: Context,
        profile: String,
        questionText: String,
        options: List<String>,
        inputType: String,
        required: Boolean,
        contextTokens: List<String>,
    ): LearnedPrediction {
        val url = endpoint(context, "/learning/predict") ?: return LearnedPrediction(
            answer = null,
            confidence = 0f,
            modelVersion = null,
        )
        val body = JSONObject()
            .put("profile", profile)
            .put("questionText", questionText)
            .put("options", JSONArray(options))
            .put("inputType", inputType)
            .put("required", required)
            .put("contextTokens", JSONArray(contextTokens))
            .put("minConfidence", MIN_CONFIDENCE.toDouble())
            .toString()
        val req = Request.Builder()
            .url(url)
            .applyAuth(context)
            .post(body.toRequestBody(jsonMediaType))
            .build()
        return runCatching {
            AiClient.client().newCall(req).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful || raw.isBlank()) {
                    return@use LearnedPrediction(answer = null, confidence = 0f, modelVersion = null)
                }
                val obj = JSONObject(raw)
                val conf = obj.optDouble("confidence", 0.0).toFloat().coerceIn(0f, 1f)
                val ans = obj.optString("answer", "").trim().ifEmpty { null }
                LearnedPrediction(
                    answer = ans,
                    confidence = conf,
                    modelVersion = obj.optString("modelVersion", "").trim().ifEmpty { null },
                    source = obj.optString("source", "model").ifBlank { "model" },
                )
            }
        }.getOrElse {
            LearnedPrediction(answer = null, confidence = 0f, modelVersion = null)
        }
    }

    fun trainProfile(context: Context, profile: String, minSamples: Int = 2): TrainResult {
        val url = endpoint(context, "/learning/train") ?: return TrainResult(false, null, 0f)
        val body = JSONObject()
            .put("profile", profile)
            .put("minSamples", minSamples)
            .toString()
        val req = Request.Builder()
            .url(url)
            .applyAuth(context)
            .post(body.toRequestBody(jsonMediaType))
            .build()
        return runCatching {
            AiClient.client().newCall(req).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful || raw.isBlank()) return@use TrainResult(false, null, 0f)
                val obj = JSONObject(raw)
                val metrics = obj.optJSONObject("metrics")
                TrainResult(
                    ok = obj.optBoolean("ok", false),
                    version = obj.optString("version", "").ifBlank { null },
                    coverage = (metrics?.optDouble("coverage", 0.0) ?: 0.0).toFloat().coerceIn(0f, 1f),
                )
            }
        }.getOrElse { TrainResult(false, null, 0f) }
    }

    fun evaluateProfile(context: Context, profile: String): EvalResult {
        val url = endpoint(context, "/learning/evaluate/${profile.uppercase()}") ?: return EvalResult(false, 0f, 1f, 0)
        val req = Request.Builder()
            .url(url)
            .applyAuth(context)
            .get()
            .build()
        return runCatching {
            AiClient.client().newCall(req).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful || raw.isBlank()) return@use EvalResult(false, 0f, 1f, 0)
                val obj = JSONObject(raw)
                EvalResult(
                    ok = true,
                    accuracy = obj.optDouble("accuracy", 0.0).toFloat().coerceIn(0f, 1f),
                    abstainRate = obj.optDouble("abstain_rate", 1.0).toFloat().coerceIn(0f, 1f),
                    samples = obj.optInt("samples", 0).coerceAtLeast(0),
                )
            }
        }.getOrElse { EvalResult(false, 0f, 1f, 0) }
    }

    private fun endpoint(context: Context, path: String): String? {
        val inspect = context.getString(com.example.safeguardassistant.R.string.ai_inspection_endpoint).trim()
        val base = AuthApi.apiBaseFromInspectUrl(inspect) ?: return null
        return "$base$path"
    }

    private fun Request.Builder.applyAuth(context: Context): Request.Builder {
        val saved = AuthStore.getToken(context)
        if (!saved.isNullOrBlank()) {
            header("Authorization", "Bearer $saved")
            return this
        }
        val b = context.getString(com.example.safeguardassistant.R.string.ai_inspection_bearer).trim()
        if (b.isNotEmpty()) {
            header("Authorization", "Bearer $b")
        }
        return this
    }
}
