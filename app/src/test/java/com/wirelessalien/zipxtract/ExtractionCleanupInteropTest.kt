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

import com.wirelessalien.zipxtract.service.ExtractFailure
import com.wirelessalien.zipxtract.service.ExtractionCancelledException
import com.wirelessalien.zipxtract.service.ExtractionSupport
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Random

/**
 * Cancel, wrong password and damaged archive handling against real archives made by 7z.exe, using the
 * desktop 7-Zip-JBinding 16.02 (same engine as the Android library). The callback mirrors the one in
 * ExtractArchiveService. Skipped when 7z.exe is missing.
 */
class ExtractionCleanupInteropTest {
    companion object {
        private const val PW = "pass w0rd!"
        private val sevenZip: String? = listOf(
            "C:\\Program Files\\7-Zip\\7z.exe", "C:\\Program Files (x86)\\7-Zip\\7z.exe"
        ).firstOrNull { File(it).isFile }
        private val root: File by lazy {
            java.nio.file.Files.createTempDirectory("zipxtract-cleanup").toFile()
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
    private lateinit var src: File
    private lateinit var userFile: File
    private val bin = ByteArray(3_000_000).also { Random(7).nextBytes(it) }

    @Before
    fun setUp() {
        work = File(root, "t" + System.nanoTime())
        src = File(work, "src").also { it.mkdirs() }
        File(src, "a.bin").writeBytes(bin)
        File(src, "b.txt").writeText("hello world")
        userFile = File(work, "existing.txt").also { it.writeText("user data") }
    }

    @After
    fun tearDown() {
        if (::work.isInitialized) work.deleteRecursively()
    }

    private fun make(name: String, vararg args: String): File {
        val target = File(work, name)
        val p = ProcessBuilder(listOf(sevenZip!!, "a", "-bd", *args, target.path, File(src, "*").path))
            .redirectErrorStream(true).start()
        p.outputStream.close()
        p.inputStream.readBytes()
        assertEquals(0, p.waitFor())
        return target
    }

    private class Outcome(val error: Throwable?, val dst: File)

    /** Mirrors ExtractArchiveService.trySevenZip: extract into a new directory, discard it on any failure. */
    private fun extract(archive: File, password: String?, cancelAfterBytes: Long = Long.MAX_VALUE): Outcome {
        val dst = File(work, "out")
        var error: Throwable? = null
        try {
            RandomAccessFileInStream(RandomAccessFile(archive, "r")).use { stream ->
                val open = object : IArchiveOpenCallback, ICryptoGetTextPassword {
                    override fun setTotal(files: Long?, bytes: Long?) {}
                    override fun setCompleted(files: Long?, bytes: Long?) {}
                    override fun cryptoGetTextPassword(): String = password ?: ""
                }
                val inArchive = SevenZip.openInArchive(null, stream, open)
                try {
                    dst.mkdirs()
                    inArchive.extract(null, false, ServiceLikeCallback(inArchive, dst, password, cancelAfterBytes))
                } finally {
                    inArchive.close()
                }
            }
        } catch (e: Throwable) {
            error = e
        }
        if (error != null) ExtractionSupport.discard(dst)
        return Outcome(error, dst)
    }

    private class ServiceLikeCallback(
        private val inArchive: IInArchive,
        private val dst: File,
        private val password: String?,
        private val cancelAfterBytes: Long
    ) : IArchiveExtractCallback, ICryptoGetTextPassword {
        private var out: BufferedOutputStream? = null
        private var encrypted = false
        private var written = 0L

        override fun getStream(index: Int, mode: ExtractAskMode?): ISequentialOutStream? {
            encrypted = inArchive.getProperty(index, PropID.ENCRYPTED) == true
            if (mode != ExtractAskMode.EXTRACT) return null
            if (inArchive.getProperty(index, PropID.IS_FOLDER) == true) return null
            val f = File(dst, inArchive.getStringProperty(index, PropID.PATH))
            out = BufferedOutputStream(FileOutputStream(f))
            return ISequentialOutStream { data -> out!!.write(data); written += data.size; data.size }
        }

        override fun prepareOperation(mode: ExtractAskMode?) {}

        override fun setOperationResult(r: ExtractOperationResult?) {
            val failure = ExtractionSupport.classify(r, encrypted)
            out?.close()
            out = null
            if (failure != null) throw ExtractionSupport.exceptionFor(failure)
        }

        override fun setTotal(total: Long) {}

        override fun setCompleted(complete: Long) {
            if (written >= cancelAfterBytes) throw ExtractionCancelledException()
        }

        override fun cryptoGetTextPassword(): String = password ?: ""
    }

    private fun assertCleanFailure(o: Outcome, failure: ExtractFailure?) {
        assertTrue("expected an error", o.error != null)
        assertEquals(failure, ExtractionSupport.failureOf(o.error))
        assertFalse("output must be removed", o.dst.exists())
        assertEquals("user data", userFile.readText())
    }

    @Test
    fun correctPasswordKeepsOutput() {
        val archive = make("ok.7z", "-p$PW", "-mx0")
        val o = extract(archive, PW)
        assertNull(o.error)
        assertTrue(File(o.dst, "a.bin").readBytes().contentEquals(bin))
    }

    @Test
    fun wrongPasswordOnEncryptedContentIsReportedAndOutputRemoved() {
        for (extra in listOf("-mx0", "-mx1")) {
            val archive = make("wp$extra.7z", "-p$PW", extra)
            assertCleanFailure(extract(archive, "wrong"), ExtractFailure.WRONG_PASSWORD)
            assertCleanFailure(extract(archive, null), ExtractFailure.WRONG_PASSWORD)
        }
    }

    @Test
    fun wrongPasswordOnEncryptedHeaderFailsWithoutOutput() {
        val archive = make("hdr.7z", "-p$PW", "-mhe=on")
        val o = extract(archive, "wrong")
        assertTrue(o.error is SevenZipException)
        assertTrue(ExtractionSupport.hasSevenZipSignature(archive))
        assertFalse(ExtractionSupport.hasSevenZipSignature(File(src, "b.txt")))
        assertFalse(o.dst.exists())
        assertEquals("user data", userFile.readText())
    }

    @Test
    fun corruptPlainArchiveIsReportedAsDamagedAndOutputRemoved() {
        val archive = make("bad.7z", "-mx0")
        RandomAccessFile(archive, "rw").use { raf ->
            raf.seek(1_000_000)
            raf.write(ByteArray(64) { 0x55 })
        }
        assertCleanFailure(extract(archive, null), ExtractFailure.DAMAGED)
    }

    @Test
    fun cancelRemovesPartialOutputAndIsDetectedThroughWrapper() {
        for (pw in listOf(null, PW)) {
            val archive = make("big${pw ?: ""}.7z", "-mx0", *(if (pw != null) arrayOf("-p$pw") else emptyArray()))
            val o = extract(archive, pw, cancelAfterBytes = 500_000)
            assertTrue("expected cancel", ExtractionSupport.isCancelled(o.error))
            assertNull(ExtractionSupport.failureOf(o.error))
            assertFalse("partial output must be removed", o.dst.exists())
            assertEquals("user data", userFile.readText())
        }
    }
}

