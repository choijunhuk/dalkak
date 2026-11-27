package app.dalkak.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WriteThenSyncTest {
    private val log = mutableListOf<String>()

    @Test
    fun aStepCancelledAfterTheWriteStillRecordsAndSyncsThePlan() = runBlocking {
        lateinit var job: Job
        job = launch {
            writeThenSync(
                Mutex(), free = { true }, busy = { log += "busy" },
                // The time limit (or a cancel) arrives while the file is being written.
                write = { withContext(Dispatchers.IO) { job.cancel(); log += "write"; "saved" } },
                record = { log += "record:$it" },
                sync = { log += "sync" },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("write", "record:saved", "sync"), log)
    }

    @Test
    fun aStepCancelledWhileWaitingForTheLockWritesNothing() = runBlocking {
        val disk = Mutex(locked = true)
        val job = launch {
            writeThenSync(disk, free = { true }, busy = {}, write = { log += "write"; "saved" }, record = { log += "record" }, sync = { log += "sync" })
        }
        kotlinx.coroutines.yield()
        job.cancelAndJoin()
        assertTrue(log.isEmpty())
    }

    @Test
    fun anIdUnderDeletionIsRefusedWithBusyAndNothingIsWritten() = runBlocking {
        val result = writeThenSync(
            Mutex(), free = { false }, busy = { log += "busy" },
            write = { log += "write"; "saved" }, record = { log += "record" }, sync = { log += "sync" },
        )
        assertEquals(null, result)
        assertEquals(listOf("busy"), log)
        assertFalse(log.contains("sync"))
    }
}
