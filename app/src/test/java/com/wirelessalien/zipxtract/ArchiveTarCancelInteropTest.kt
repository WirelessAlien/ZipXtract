/*
 *  Copyright (C) 2023  WirelessAlien <https://github.com/WirelessAlien>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.wirelessalien.zipxtract

import com.wirelessalien.zipxtract.service.ExtractionCancelledException
import com.wirelessalien.zipxtract.service.ExtractionSupport
import net.sf.sevenzipjbinding.IOutCreateCallback
import net.sf.sevenzipjbinding.IOutItemTar
import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.OutItemFactory
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.Date
import java.util.Random

/**
 * Cancel handling of the TAR creation in ArchiveTarService, run on the desktop 7-Zip-JBinding 16.02
 * (same engine as the Android library). The callback mirrors createArchiveCallback in the service.
 * Skipped when 7z.exe is missing.
 */
class ArchiveTarCancelInteropTest {
    companion object {
        private val sevenZip: String? = listOf(
            "C:\\Program Files\\7-Zip\\7z.exe", "C:\\Program Files (x86)\\7-Zip\\7z.exe"
        ).firstOrNull { File(it).isFile }
        private val root: File by lazy {
            java.nio.file.Files.createTempDirectory("zipxtract-tar-cancel").toFile()
        }

        @AfterClass
        @JvmStatic
        fun cleanUp() {
            if (sevenZip != null) root.deleteRecursively()
        }

        @BeforeClass
        @JvmStatic
        fun initEngine() {
            assumeTrue("7z.exe not found", sevenZip != null)
            SevenZip.initSevenZipFromPlatformJAR()
        }
    }

    private lateinit var work: File
    private lateinit var files: List<String>
    private lateinit var userFile: File

    @Before
    fun setUp() {
        work = File(root, "t" + System.nanoTime())
        val src = File(work, "src").also { it.mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(3_000_000).also { Random(7).nextBytes(it) })
        File(src, "b.txt").writeText("hello world")
        files = listOf(File(src, "a.bin").path, File(src, "b.txt").path)
        userFile = File(work, "existing.tar").also { it.writeText("user data") }
    }

    @After
    fun tearDown() {
        if (::work.isInitialized) work.deleteRecursively()
    }

    private fun callback(cancel: Boolean) = object : IOutCreateCallback<IOutItemTar> {
        override fun setOperationResult(operationResultOk: Boolean) {}
        override fun setTotal(total: Long) {}
        override fun setCompleted(complete: Long) {
            if (cancel) throw ExtractionCancelledException()
        }

        override fun getItemInformation(index: Int, outItemFactory: OutItemFactory<IOutItemTar>): IOutItemTar {
            val item = outItemFactory.createOutItem()
            val file = File(files[index])
            item.dataSize = file.length()
            item.propertyPath = file.name
            item.propertyIsDir = false
            item.propertyLastModificationTime = Date(file.lastModified())
            return item
        }

        override fun getStream(i: Int): ISequentialInStream =
            RandomAccessFileInStream(RandomAccessFile(files[i], "r"))
    }

    /** Mirrors the TAR_ONLY path of ArchiveTarService.createTarFile: returns the error, discards the output unless completed. */
    private fun createTar(target: File, cancel: Boolean): Throwable? {
        var error: Throwable? = null
        var completed = false
        try {
            RandomAccessFile(target, "rw").use { raf ->
                val outArchive = SevenZip.openOutArchiveTar()
                try {
                    outArchive.createArchive(RandomAccessFileOutStream(raf), files.size, callback(cancel))
                } finally {
                    outArchive.close()
                }
            }
            completed = true
        } catch (e: SevenZipException) {
            error = e
        } finally {
            if (!completed) ExtractionSupport.discard(target)
        }
        return error
    }

    @Test
    fun cancelIsDetectedAndLeavesNoPartialOutput() {
        val target = File(work, "out.tar")
        val error = createTar(target, cancel = true)
        assertNotNull("cancel must surface as an exception", error)
        assertTrue("typed cancel must be detected through the wrapper", ExtractionSupport.isCancelled(error))
        assertFalse("partial tar must be removed", target.exists())
    }

    @Test
    fun cancelKeepsPreExistingFiles() {
        createTar(File(work, "out (1).tar"), cancel = true)
        assertTrue(userFile.exists())
        assertEquals("user data", userFile.readText())
    }

    @Test
    fun completedRunKeepsOutputAndSevenZipReadsIt() {
        val target = File(work, "out.tar")
        assertEquals(null, createTar(target, cancel = false))
        assertTrue(target.length() > 3_000_000)
        val p = ProcessBuilder(listOf(sevenZip!!, "t", "-bd", target.path)).redirectErrorStream(true).start()
        p.outputStream.close()
        p.inputStream.readBytes()
        assertEquals(0, p.waitFor())
    }
}

