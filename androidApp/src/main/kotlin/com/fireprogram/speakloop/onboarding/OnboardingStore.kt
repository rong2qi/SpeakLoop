package com.fireprogram.speakloop.onboarding

import android.content.Context

/** Tiny storage seam so the completion gate is JVM-testable without Android preferences. */
interface OnboardingStorage {
    fun read(): Boolean?
    /** Synchronous persistence is intentional: a successful return is the completion boundary. */
    fun commitCompleted(): Boolean
    /** Removes the marker synchronously after corruption or a failed commit. */
    fun clear(): Boolean
}

/**
 * Stores exactly one app-private completion boolean. Invalid or missing bytes fail closed, so
 * onboarding is shown again rather than accidentally skipped after storage corruption.
 */
open class OnboardingStore(private val storage: OnboardingStorage) {
    fun isCompleted(): Boolean = try {
        storage.read() == true
    } catch (_: Exception) {
        rollback()
        false
    }

    fun markCompleted(): Boolean {
        val committed = try { storage.commitCompleted() } catch (_: Exception) { false }
        if (!committed) { rollback(); return false }
        val verified = try { storage.read() == true } catch (_: Exception) { false }
        if (!verified) rollback()
        return verified
    }

    private fun rollback() { try { storage.clear() } catch (_: Exception) { /* fail closed */ } }
}

class AndroidOnboardingStore(context: Context) : OnboardingStore(SharedPreferencesOnboardingStorage(context))

private class SharedPreferencesOnboardingStorage(context: Context) : OnboardingStorage {
    private val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    override fun read(): Boolean? = if (preferences.contains(KEY)) preferences.getBoolean(KEY, false) else null
    override fun commitCompleted(): Boolean = preferences.edit().putBoolean(KEY, true).commit()
    override fun clear(): Boolean = preferences.edit().remove(KEY).commit()

    private companion object {
        const val PREFS = "speakloop.onboarding.v1"
        const val KEY = "completed"
    }
}
