package com.example.safeguardassistant.form

import android.content.Context
import android.util.Log
import com.example.safeguardassistant.InspectionProfile
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object FormDemonstrationRecorder {
    private const val TAG = "FormDemoRecorder"
    private const val PREFS = "learning_poc_state"
    private const val KEY_OBSERVE_ONLY_PREFIX = "observe_only_"
    private const val KEY_RECORDING_PREFIX = "recording_enabled_"
    private val worker = Executors.newSingleThreadExecutor()
    private val recentlySent = LinkedHashMap<String, Long>()
    private val profileInsertCounters = HashMap<String, Int>()
    private val profileLastTrainAt = HashMap<String, Long>()
    private const val DEDUP_WINDOW_MS = 45_000L
    private const val TRAIN_EVERY_N_INSERTS = 12
    private const val TRAIN_COOLDOWN_MS = 90_000L

    data class TrainingSnapshot(
        val train: LearningClient.TrainResult,
        val eval: LearningClient.EvalResult,
    )

    fun shouldObserveOnly(appContext: Context, profile: InspectionProfile): Boolean {
        // PoC começa em modo observação para aprender com preenchimento manual.
        if (profile != InspectionProfile.FI_OCCUPIED) return false
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_OBSERVE_ONLY_PREFIX + profile.name, true)
    }

    fun setObserveOnly(appContext: Context, profile: InspectionProfile, enabled: Boolean) {
        if (profile != InspectionProfile.FI_OCCUPIED) return
        appContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_OBSERVE_ONLY_PREFIX + profile.name, enabled)
            .apply()
    }

    fun isRecordingEnabled(appContext: Context, profile: InspectionProfile): Boolean {
        if (profile != InspectionProfile.FI_OCCUPIED) return true
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_RECORDING_PREFIX + profile.name, true)
    }

    fun setRecordingEnabled(appContext: Context, profile: InspectionProfile, enabled: Boolean) {
        if (profile != InspectionProfile.FI_OCCUPIED) return
        appContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RECORDING_PREFIX + profile.name, enabled)
            .apply()
    }

    fun trainNow(
        appContext: Context,
        profile: InspectionProfile,
        minSamples: Int = 2,
    ): TrainingSnapshot {
        val train = LearningClient.trainProfile(appContext, profile.name, minSamples)
        val eval = LearningClient.evaluateProfile(appContext, profile.name)
        if (train.ok && eval.ok && eval.samples > 0) {
            setObserveOnly(appContext, profile, enabled = false)
        }
        return TrainingSnapshot(train = train, eval = eval)
    }

    fun observeAnsweredBlocks(
        appContext: Context,
        profile: InspectionProfile,
        blocks: List<QuestionBlockF>,
    ) {
        if (blocks.isEmpty()) return
        if (!isRecordingEnabled(appContext, profile)) return
        val now = System.currentTimeMillis()
        pruneOld(now)
        for (b in blocks) {
            if (!b.answered || b.answerState != AnswerStatus.ANSWERED) continue
            val answer = resolvedAnswer(b) ?: continue
            val ex = buildExample(profile, b, answer)
            val dedupKey = "${ex.profile}|${ex.questionKey}|${ex.answer}|${ex.blockFingerprint}"
            synchronized(recentlySent) {
                if (recentlySent.containsKey(dedupKey)) continue
                recentlySent[dedupKey] = now
            }
            worker.execute {
                val ok = LearningClient.recordDemonstration(appContext, ex)
                Log.d(TAG, "record demo q=${ex.questionKey.take(42)} ans=${ex.answer.take(24)} ok=$ok")
                if (ok) {
                    maybeTriggerTraining(appContext, profile.name)
                }
            }
        }
    }

    fun shutdown() {
        runCatching {
            worker.shutdown()
            worker.awaitTermination(150, TimeUnit.MILLISECONDS)
        }
    }

    private fun resolvedAnswer(b: QuestionBlockF): String? {
        val selected = b.selectedAnswer?.trim()
        if (!selected.isNullOrEmpty()) return selected
        val opt = b.options.firstOrNull { it.selected }?.label?.trim()
        if (!opt.isNullOrEmpty()) return opt
        if (b.inputType == InputType.TEXT || b.inputType == InputType.DATE || b.inputType == InputType.NUMBER) {
            return b.answerReason?.takeIf { it.startsWith("field-value", true) }?.let {
                b.selectedAnswer?.trim()
            }
        }
        return null
    }

    private fun buildExample(
        profile: InspectionProfile,
        b: QuestionBlockF,
        answer: String,
    ): DemonstrationExample {
        val options = b.options.map { it.label.trim() }.filter { it.isNotEmpty() }.distinct()
        val ctx = (listOf(b.questionText) + b.ocrLinesInBand.map { it.text })
            .map { it.substringBefore("@@").trim().lowercase() }
            .filter { it.length >= 3 }
            .distinct()
            .take(14)
        val qKey = normalizeQuestionKey(b.questionText)
        val fp = fingerprint(b, options)
        return DemonstrationExample(
            profile = profile.name,
            questionText = b.questionText,
            questionKey = qKey,
            options = options,
            answer = answer.trim(),
            inputType = b.inputType.name,
            required = b.required,
            blockFingerprint = fp,
            contextTokens = ctx,
            verified = true,
            source = "observed_answered_block",
        )
    }

    private fun normalizeQuestionKey(q: String): String =
        q.lowercase()
            .substringBefore("?")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(140)

    private fun fingerprint(b: QuestionBlockF, options: List<String>): String {
        val raw = buildString {
            append(normalizeQuestionKey(b.questionText))
            append('|')
            append(b.inputType.name)
            append('|')
            append(b.required)
            append('|')
            append(options.joinToString("||") { it.lowercase() })
        }
        val md = MessageDigest.getInstance("SHA-256")
        val hash = md.digest(raw.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }.take(24)
    }

    private fun pruneOld(nowMs: Long) {
        synchronized(recentlySent) {
            val it = recentlySent.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (nowMs - e.value > DEDUP_WINDOW_MS) it.remove()
            }
        }
    }

    private fun maybeTriggerTraining(appContext: Context, profile: String) {
        val now = System.currentTimeMillis()
        val shouldTrain = synchronized(profileInsertCounters) {
            val c = (profileInsertCounters[profile] ?: 0) + 1
            profileInsertCounters[profile] = c
            val last = profileLastTrainAt[profile] ?: 0L
            if (c >= TRAIN_EVERY_N_INSERTS && now - last >= TRAIN_COOLDOWN_MS) {
                profileInsertCounters[profile] = 0
                profileLastTrainAt[profile] = now
                true
            } else {
                false
            }
        }
        if (!shouldTrain) return
        val train = LearningClient.trainProfile(appContext, profile, minSamples = 2)
        if (!train.ok) {
            Log.w(TAG, "train profile failed profile=$profile")
            return
        }
        val eval = LearningClient.evaluateProfile(appContext, profile)
        Log.i(
            TAG,
            "trained profile=$profile version=${train.version} coverage=${"%.2f".format(train.coverage)} " +
                "eval_ok=${eval.ok} acc=${"%.2f".format(eval.accuracy)} abstain=${"%.2f".format(eval.abstainRate)} " +
                "samples=${eval.samples}",
        )
        if (train.ok && eval.ok && eval.samples > 0) {
            runCatching { InspectionProfile.valueOf(profile) }
                .onSuccess { setObserveOnly(appContext, it, enabled = false) }
            Log.i(TAG, "observe-only disabled for profile=$profile (model ready)")
        }
    }
}
