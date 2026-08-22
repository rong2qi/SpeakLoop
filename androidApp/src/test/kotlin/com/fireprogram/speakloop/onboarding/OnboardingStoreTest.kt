package com.fireprogram.speakloop.onboarding

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingStoreTest {
    @Test fun `missing and corrupt values fail closed`() {
        val storage = MemoryStorage()
        val store = OnboardingStore(storage)
        assertFalse(store.isCompleted())
        storage.readFailure = true
        assertFalse(store.isCompleted())
        assertTrue(storage.clearCalls == 1)
        assertFalse(storage.value == true)
    }
    @Test fun `completion requires storage commit`() {
        val storage = MemoryStorage()
        val store = OnboardingStore(storage)
        assertTrue(store.markCompleted())
        assertTrue(store.isCompleted())
        val failing = MemoryStorage(commitResult = false, mutateBeforeFailure = true)
        assertFalse(OnboardingStore(failing).markCompleted())
        assertFalse(OnboardingStore(failing).isCompleted())
        assertTrue(failing.clearCalls == 1)
    }
    @Test fun `read write and rollback exceptions all fail closed`() {
        val readThrow = MemoryStorage().also { it.readFailure=true }
        assertFalse(OnboardingStore(readThrow).isCompleted())
        val writeThrow = MemoryStorage().also { it.commitFailure=true }
        assertFalse(OnboardingStore(writeThrow).markCompleted())
        val rollbackThrow = MemoryStorage(commitResult=false,mutateBeforeFailure=true).also { it.clearFailure=true }
        assertFalse(OnboardingStore(rollbackThrow).markCompleted())
    }
    private class MemoryStorage(private val commitResult:Boolean=true,private val mutateBeforeFailure:Boolean=false) : OnboardingStorage {
        var value:Boolean?=null; var readFailure=false; var commitFailure=false; var clearFailure=false; var clearCalls=0
        override fun read():Boolean? { if(readFailure) throw IllegalStateException("corrupt"); return value }
        override fun commitCompleted():Boolean { if(commitFailure) throw IllegalStateException("disk"); if(commitResult||mutateBeforeFailure)value=true; return commitResult }
        override fun clear():Boolean { clearCalls++; value=null; if(clearFailure)throw IllegalStateException("disk"); return true }
    }
}
