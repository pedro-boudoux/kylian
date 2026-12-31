package com.kylian.dictation.local

import org.junit.Test
import java.io.File

class ReadAheadTest {
    @Test
    fun neverFails() {
        val file = File.createTempFile("model", ".bin")
        file.readAhead()
        file.writeBytes(ByteArray(3_000_000))
        file.readAhead()
        file.readAhead(bytes = 100)
        file.delete()
        file.readAhead()
    }
}
