package com.example.safeguardassistant

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * Lê sinalizadores de [R.raw.fi_occupied] (JSON canônico) para o perfil FI Ocupado.
 */
object FormFillPolicies {

    private const val TAG = "FormFillPolicies"

    @Volatile
    private var fiOccupied: FiOccupiedPolicy? = null

    data class FiOccupiedPolicy(
        val onlyFillRequiredRed: Boolean,
        val neverOverwriteExisting: Boolean,
    ) {
        companion object {
            val DEFAULT = FiOccupiedPolicy(
                onlyFillRequiredRed = false,
                neverOverwriteExisting = true,
            )
        }
    }

    private fun loadFiOccupied(context: Context): FiOccupiedPolicy {
        fiOccupied?.let { return it }
        val s = runCatching {
            context.applicationContext.resources.openRawResource(R.raw.fi_occupied).bufferedReader()
                .use { it.readText() }
        }.getOrNull() ?: return FiOccupiedPolicy.DEFAULT.also { fiOccupied = it }
        return try {
            val root = JSONObject(s)
            val pol = FiOccupiedPolicy(
                onlyFillRequiredRed = root.optBoolean("only_fill_required_red", false),
                neverOverwriteExisting = root.optBoolean("never_overwrite_existing_answer", true),
            )
            fiOccupied = pol
            pol
        } catch (e: Exception) {
            Log.e(TAG, "parse fi_occupied", e)
            FiOccupiedPolicy.DEFAULT.also { fiOccupied = it }
        }
    }

    fun forProfile(context: Context, profile: InspectionProfile): FiOccupiedPolicy =
        when (profile) {
            InspectionProfile.FI_OCCUPIED -> loadFiOccupied(context)
            else -> FiOccupiedPolicy.DEFAULT
        }

    fun onlyFillRequiredEnabled(profile: InspectionProfile, appContext: Context): Boolean {
        if (profile != InspectionProfile.FI_OCCUPIED) return false
        return forProfile(appContext, profile).onlyFillRequiredRed
    }
}
