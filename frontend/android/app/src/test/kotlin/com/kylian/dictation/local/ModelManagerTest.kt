package com.kylian.dictation.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class ModelManagerTest {
    @Test
    fun refusesDownloadWhenDiskSpaceIsInsufficient() = runBlocking {
        val dir = createTempDirectory("kylian-model-space").toFile()
        try {
            val manager = ModelManager(
                modelsDir = dir,
                scope = this,
                ioDispatcher = Dispatchers.IO,
                availableBytes = { 10_000_000L },
            )
            manager.startDownload(ParakeetModel.ULTRA)
            repeat(50) {
                if (manager.downloadState.value is ModelDownloadState.Failed) return@repeat
                delay(20)
            }
            assertEquals(
                ModelDownloadState.Failed(ParakeetModel.ULTRA.id, DownloadError.NO_SPACE),
                manager.downloadState.value,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun leavesRoomForWhatAModelNeedsBesidesItsOwnFile() = runBlocking {
        val dir = createTempDirectory("kylian-writer-space").toFile()
        try {
            val manager = ModelManager(
                modelsDir = dir,
                scope = this,
                models = listOf(WriterModel),
                availableBytes = { WriterModel.sizeBytes + 100_000_000L },
                openConnection = { throw AssertionError("Nothing may be downloaded") },
            )
            manager.startDownload(WriterModel)
            eventually { manager.downloadState.value is ModelDownloadState.Failed }
            assertEquals(
                ModelDownloadState.Failed(WriterModel.id, DownloadError.NO_SPACE),
                manager.downloadState.value,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    /** A complete download, waiting to be checked. The file takes no space on the disk. */
    private fun downloaded(dir: File) = File(dir, "${ParakeetModel.ULTRA.fileName}.part").also { part ->
        java.io.RandomAccessFile(part, "rw").use { it.setLength(ParakeetModel.ULTRA.sizeBytes) }
    }

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(30_000) { while (!condition()) delay(10) }

    @Test
    fun rejectsAFileOfTheRightSizeWithTheWrongContents() = runBlocking {
        val dir = createTempDirectory("kylian-model-corrupt").toFile()
        try {
            val part = downloaded(dir)
            val manager = ModelManager(dir, this, Dispatchers.IO, availableBytes = { 2_000_000_000L })
            manager.startDownload(ParakeetModel.ULTRA)
            eventually { manager.downloadState.value is ModelDownloadState.Failed }
            assertEquals(
                ModelDownloadState.Failed(ParakeetModel.ULTRA.id, DownloadError.VERIFICATION_FAILED),
                manager.downloadState.value,
            )
            assertFalse(part.exists())
            assertFalse(manager.isInstalled(ParakeetModel.ULTRA))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancellingWhileTheDownloadIsCheckedDoesNotInstallIt() = runBlocking {
        val dir = createTempDirectory("kylian-model-cancel").toFile()
        try {
            downloaded(dir)
            val checking = CompletableDeferred<Unit>()
            val finishCheck = CompletableDeferred<Unit>()
            var cancelling = true
            val manager = ModelManager(
                dir,
                this,
                Dispatchers.IO,
                availableBytes = { 2_000_000_000L },
                sha256 = {
                    // Even a check that cannot be interrupted must not end in an installed model.
                    if (cancelling) withContext(NonCancellable) {
                        checking.complete(Unit)
                        finishCheck.await()
                    }
                    ParakeetModel.ULTRA.sha256
                },
            )
            manager.startDownload(ParakeetModel.ULTRA)
            checking.await()
            manager.cancelDownload()
            finishCheck.complete(Unit)
            delay(200)
            assertFalse(manager.isInstalled(ParakeetModel.ULTRA))
            assertEquals(ModelDownloadState.Idle, manager.downloadState.value)

            cancelling = false
            manager.startDownload(ParakeetModel.ULTRA)
            eventually { manager.isInstalled(ParakeetModel.ULTRA) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deleteModelUnloadsAndRemovesFile() = runBlocking {
        val dir = createTempDirectory("kylian-model-del").toFile()
        try {
            val unloaded = mutableListOf<DownloadableModel>()
            val target = File(dir, ParakeetModel.ULTRA.fileName)
            target.writeBytes(byteArrayOf(1, 2, 3))
            val manager = ModelManager(
                modelsDir = dir,
                scope = this,
                ioDispatcher = Dispatchers.IO,
                onBeforeDelete = { unloaded += it },
            )
            manager.deleteModel(ParakeetModel.ULTRA)
            repeat(50) {
                if (!target.exists() && unloaded.size == 1) return@repeat
                delay(20)
            }
            assertFalse(target.exists())
            assertEquals(listOf(ParakeetModel.ULTRA), unloaded)
            assertTrue(manager.installedIds.value.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
