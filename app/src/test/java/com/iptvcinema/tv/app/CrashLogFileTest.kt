package com.iptvcinema.tv.app

import org.junit.Assert.assertTrue
import org.junit.Test

class CrashLogFileTest {
    @Test
    fun `crash log names the thread, the heap and the stack`() {
        val text = CrashLogFile.format(Thread(null, {}, "ExoPlayer:Playback"), IllegalStateException("boom"), nowMs = 0)
        assertTrue(text.contains("thread: ExoPlayer:Playback"))
        assertTrue(text.contains("heap: "))
        assertTrue(text.contains("IllegalStateException: boom"))
    }
}
