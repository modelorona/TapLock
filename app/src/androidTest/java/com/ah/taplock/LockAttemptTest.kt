package com.ah.taplock

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class LockAttemptTest {
    @Test
    fun disconnectedAndRejectedAttempts_preserveCountUntilSuccessfulLock() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val prefs = context.getSharedPreferences(context.getString(R.string.shared_pref_name), Context.MODE_PRIVATE)
        val key = context.getString(R.string.lock_count)
        val original = if (prefs.contains(key)) prefs.getInt(key, 0) else null

        instrumentation.runOnMainSync {
            try {
                prefs.edit().putInt(key, 7).apply()
                attemptLock(context, connected = false) { error("Disconnected service attempted a lock") }
                assertEquals(7, prefs.getInt(key, 0))

                var attempts = 0
                val lock = { ++attempts == 2 }
                attemptLock(context, connected = true, lock)
                assertEquals(7, prefs.getInt(key, 0))
                attemptLock(context, connected = true, lock)
                assertEquals(8, prefs.getInt(key, 0))
                assertEquals(2, attempts)
            } finally {
                if (original == null) prefs.edit().remove(key).apply()
                else prefs.edit().putInt(key, original).apply()
            }
        }
    }
}
