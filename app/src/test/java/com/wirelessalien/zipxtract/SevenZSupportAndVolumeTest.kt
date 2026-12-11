/*
 *  Copyright (C) 2026  WirelessAlien <https://github.com/WirelessAlien>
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

import com.wirelessalien.zipxtract.service.ArchiveBackupPreservedException
import com.wirelessalien.zipxtract.service.ArchiveSplitZipService
import com.wirelessalien.zipxtract.service.ExtractionSupport
import com.wirelessalien.zipxtract.service.SevenZUpdateSupport
import com.wirelessalien.zipxtract.service.SevenZVolumeSplitter
import com.wirelessalien.zipxtract.service.TooManyVolumesException
import com.wirelessalien.zipxtract.service.VolumedOutStream
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.IArchiveOpenVolumeCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.IInStream
import net.sf.sevenzipjbinding.IOutCreateCallback
import net.sf.sevenzipjbinding.IOutItem7z
import net.sf.sevenzipjbinding.ISeekableStream
import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.OutItemFactory
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.impl.VolumedArchiveInStream
import net.sf.sevenzipjbinding.util.ByteArrayStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.util.Date
import java.util.Random

class SevenZSupportAndVolumeTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun initEngine() {
            SevenZip.initSevenZipFromPlatformJAR()
        }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun create7zArchive(
        outStream: net.sf.sevenzipjbinding.IOutStream,
        entries: List<Pair<String, ByteArray?>>,
        level: Int,
        solid: Boolean,
        password: String? = null,
        headerEncryption: Boolean = false
    ) {
        val outArchive = SevenZip.openOutArchive7z()
        try {
            if (!password.isNullOrEmpty() && headerEncryption) {
                outArchive.setHeaderEncryption(true)
            }
            outArchive.setLevel(level)
            outArchive.setSolid(solid)
            outArchive.createArchive(
                outStream,
                entries.size,
                object : IOutCreateCallback<IOutItem7z>, ICryptoGetTextPassword {
                    override fun cryptoGetTextPassword(): String? = password
                    override fun setOperationResult(operationResultOk: Boolean) {}
                    override fun setTotal(total: Long) {}
                    override fun setCompleted(complete: Long) {}

                    override fun getItemInformation(index: Int, factory: OutItemFactory<IOutItem7z>): IOutItem7z {
                        val (path, bytes) = entries[index]
                        return factory.createOutItem().apply {
                            propertyPath = path
                            propertyLastModificationTime = Date(1_700_000_000_000L)
                            if (bytes == null) {
                                propertyIsDir = true
                                dataSize = 0L
                            } else {
                                dataSize = bytes.size.toLong()
                            }
                        }
                    }

                    override fun getStream(index: Int): ISequentialInStream? {
                        val bytes = entries[index].second ?: return null
                        return ByteArrayStream(bytes, false)
                    }
                }
            )
        } finally {
            outArchive.close()
        }
    }

    private fun extractAllFromVolumes(firstVolume: File, password: String? = null): Map<String, ByteArray?> {
        val dir = firstVolume.parentFile!!
        val opened = mutableListOf<RandomAccessFile>()
        val openVol = object : IArchiveOpenVolumeCallback {
            override fun getProperty(propID: PropID?): Any? = null
            override fun getStream(filename: String?): IInStream? {
                val f = File(dir, File(filename ?: return null).name)
                if (!f.exists()) return null
                val raf = RandomAccessFile(f, "r")
                opened.add(raf)
                return RandomAccessFileInStream(raf)
            }
        }
        val openCb = object : IArchiveOpenCallback, ICryptoGetTextPassword {
            override fun setTotal(files: Long?, bytes: Long?) {}
            override fun setCompleted(files: Long?, bytes: Long?) {}
            override fun cryptoGetTextPassword(): String = password.orEmpty()
        }
        val inStream = VolumedArchiveInStream(firstVolume.name, openVol)
        val inArchive: IInArchive = SevenZip.openInArchive(null, inStream, openCb)
        try {
            val result = linkedMapOf<String, ByteArray?>()
            val buffers = hashMapOf<Int, ByteArrayOutputStream>()
            inArchive.extract(null, false, object : IArchiveExtractCallback, ICryptoGetTextPassword {
                private var current = -1
                override fun getStream(index: Int, mode: ExtractAskMode?): ISequentialOutStream? {
                    current = index
                    val path = inArchive.getStringProperty(index, PropID.PATH).replace("\\", "/")
                    val isDir = inArchive.getProperty(index, PropID.IS_FOLDER) == true
                    if (isDir) {
                        result[path] = null
                        return null
                    }
                    if (mode != ExtractAskMode.EXTRACT) return null
                    val baos = ByteArrayOutputStream()
                    buffers[index] = baos
                    return ISequentialOutStream { data ->
                        baos.write(data)
                        data.size
                    }
                }

                override fun prepareOperation(mode: ExtractAskMode?) {}
                override fun setOperationResult(opResult: ExtractOperationResult?) {
                    assertEquals(ExtractOperationResult.OK, opResult)
                    val path = inArchive.getStringProperty(current, PropID.PATH).replace("\\", "/")
                    if (inArchive.getProperty(current, PropID.IS_FOLDER) != true) {
                        result[path] = buffers[current]?.toByteArray() ?: ByteArray(0)
                    }
                }

                override fun setTotal(total: Long) {}
                override fun setCompleted(complete: Long) {}
                override fun cryptoGetTextPassword(): String = password.orEmpty()
            })
            return result
        } finally {
            inArchive.close()
            opened.forEach { it.close() }
        }
    }

    @Test
    fun volumedOutStreamCreatesValidSplit7zWithoutSingleArchiveTempFile() {
        val dir = tempFolder.newFolder("split_stream")
        val baseArchive = File(dir, "bundle.7z")
        val randomBytes = ByteArray(150_000).also { Random(42).nextBytes(it) }
        val entries = listOf(
            "emptyDir" to null,
            "hello.txt" to "Hello split world!".toByteArray(),
            "nested/blob.bin" to randomBytes,
            "nested/zero.bin" to ByteArray(0)
        )

        val vOut = VolumedOutStream(baseArchive, volumeSize = 16 * 1024L)
        vOut.use {
            create7zArchive(it, entries, level = 5, solid = true, password = "secret", headerEncryption = true)
        }

        // Never created the unsplit intermediate file
        assertFalse(baseArchive.exists())
        val volumes = vOut.volumes
        assertTrue("Expected multiple volumes, got ${volumes.size}", volumes.size > 1)
        assertTrue(SevenZVolumeSplitter.hasAnyVolume(baseArchive))
        for (i in 0 until volumes.size - 1) {
            assertEquals(16 * 1024L, volumes[i].length())
        }
        assertTrue(volumes.last().length() in 1L..(16 * 1024L))

        val extracted = extractAllFromVolumes(volumes.first(), password = "secret")
        assertEquals(entries.size, extracted.size)
        assertEquals(null, extracted["emptyDir"])
        assertArrayEquals("Hello split world!".toByteArray(), extracted["hello.txt"])
        assertArrayEquals(randomBytes, extracted["nested/blob.bin"])
        assertArrayEquals(ByteArray(0), extracted["nested/zero.bin"])
    }

    @Test
    fun volumedOutStreamFailsFastOnTooManyVolumesAndDeletesPartialVolumes() {
        val dir = tempFolder.newFolder("too_many_vols")
        val baseArchive = File(dir, "huge.7z")
        val data = ByteArray(50_000).also { Random(99).nextBytes(it) }
        val vOut = VolumedOutStream(baseArchive, volumeSize = 32L)
        try {
            vOut.use {
                create7zArchive(it, listOf("data.bin" to data), level = 0, solid = false)
            }
            fail("Expected TooManyVolumesException")
        } catch (e: SevenZipException) {
            val cause = SevenZVolumeSplitter.tooManyVolumesOf(e)
            assertNotNull("Expected TooManyVolumesException in cause chain, got $e", cause)
            assertEquals(SevenZVolumeSplitter.MAX_VOLUMES, cause!!.limit)
        } finally {
            vOut.deleteVolumes()
        }
        assertFalse(SevenZVolumeSplitter.hasAnyVolume(baseArchive))
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun volumedOutStreamCancelsAndCleansUpVolumes() {
        val dir = tempFolder.newFolder("cancel_vols")
        val baseArchive = File(dir, "cancel.7z")
        var cancelled = false
        val vOut = VolumedOutStream(baseArchive, volumeSize = 4096L) { cancelled }
        try {
            vOut.use {
                // Trigger cancellation after writing the first chunk
                val payload = ByteArray(20_000).also { Random(1).nextBytes(it) }
                it.write(payload)
                cancelled = true
                it.write(payload)
            }
            fail("Expected cancellation exception")
        } catch (e: SevenZipException) {
            assertTrue(ExtractionSupport.isCancelled(e))
        } finally {
            vOut.deleteVolumes()
        }
        assertFalse(SevenZVolumeSplitter.hasAnyVolume(baseArchive))
    }

    @Test
    fun volumedOutStreamSeekAndSetSizeAcrossVolumesWorkCorrectly() {
        val dir = tempFolder.newFolder("seek_setsize")
        val baseArchive = File(dir, "seek.7z")
        VolumedOutStream(baseArchive, volumeSize = 10L).use { stream ->
            assertEquals(0, stream.write(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)) - 12)
            assertEquals(2, stream.volumes.size)
            assertEquals(12L, stream.seek(0L, ISeekableStream.SEEK_END))
            assertEquals(0L, stream.seek(0L, ISeekableStream.SEEK_SET))
            stream.write(byteArrayOf(99))
            assertEquals(1L, stream.seek(0L, ISeekableStream.SEEK_CUR))
            // Grow via setSize across a new volume, then shrink back to 1 volume
            stream.setSize(25L)
            assertEquals(3, stream.volumes.size)
            assertEquals(10L, stream.volumes[0].length())
            assertEquals(10L, stream.volumes[1].length())
            assertEquals(5L, stream.volumes[2].length())

            stream.setSize(5L)
            assertEquals(1, stream.volumes.size)
            assertEquals(5L, stream.volumes[0].length())
            assertFalse(SevenZVolumeSplitter.volumeFile(baseArchive, 2).exists())
            assertEquals(99, stream.volumes[0].readBytes()[0].toInt())
        }
    }

    @Test
    fun verifyPasswordPicksSmallestNonZeroEncryptedFileAndValidatesCorrectly() {
        val dir = tempFolder.newFolder("verify_pw")
        val archiveFile = File(dir, "non_solid.7z")
        val bigData = ByteArray(200_000).also { Random(7).nextBytes(it) }
        val entries = listOf(
            "0_empty.txt" to ByteArray(0),
            "1_big.bin" to bigData,
            "2_tiny.txt" to "hi".toByteArray()
        )
        RandomAccessFile(archiveFile, "rw").use { raf ->
            create7zArchive(
                net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream(raf),
                entries,
                level = 0,
                solid = false,
                password = "pw!"
            )
        }

        RandomAccessFile(archiveFile, "r").use { raf ->
            val inArchive = SevenZip.openInArchive(null, RandomAccessFileInStream(raf))
            try {
                val encrypted = (0 until inArchive.numberOfItems).filter {
                    inArchive.getProperty(it, PropID.ENCRYPTED) == true &&
                        inArchive.getProperty(it, PropID.IS_FOLDER) != true
                }
                val chosen = SevenZUpdateSupport.pickVerificationIndex(inArchive, encrypted)
                // Must skip index 0 (0-byte) and index 1 (200KB), picking index 2 (2 bytes)
                assertEquals(2, chosen)
                assertTrue(SevenZUpdateSupport.verifyPassword(inArchive, "pw!"))
                assertFalse(SevenZUpdateSupport.verifyPassword(inArchive, "wrong"))
                assertFalse(SevenZUpdateSupport.verifyPassword(inArchive, null))
            } finally {
                inArchive.close()
            }
        }
    }

    @Test
    fun verifyPasswordWorksOnSolidStoredAndCompressedEncryptedArchives() {
        val dir = tempFolder.newFolder("verify_pw_solid")
        val entries = listOf(
            "0_empty.txt" to ByteArray(0),
            "1_first.bin" to ByteArray(80_000).also { Random(11).nextBytes(it) },
            "2_second.txt" to "small".toByteArray()
        )
        for (level in listOf(0, 5)) {
            val archiveFile = File(dir, "solid_$level.7z")
            RandomAccessFile(archiveFile, "rw").use { raf ->
                create7zArchive(
                    net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream(raf),
                    entries,
                    level = level,
                    solid = true,
                    password = "pw!"
                )
            }
            RandomAccessFile(archiveFile, "r").use { raf ->
                val inArchive = SevenZip.openInArchive(null, RandomAccessFileInStream(raf))
                try {
                    val encrypted = (0 until inArchive.numberOfItems).filter {
                        inArchive.getProperty(it, PropID.ENCRYPTED) == true &&
                            inArchive.getProperty(it, PropID.IS_FOLDER) != true
                    }
                    // level 0 disables solid mode (block 0 = 80KB, block 1 = 5B -> picks 2);
                    // level 5 solid puts both in block 0 -> picks earliest non-zero item (1).
                    val expectedIndex = if (level == 0) 2 else 1
                    assertEquals(expectedIndex, SevenZUpdateSupport.pickVerificationIndex(inArchive, encrypted))
                    assertTrue("level=$level valid password", SevenZUpdateSupport.verifyPassword(inArchive, "pw!"))
                    assertFalse("level=$level wrong password", SevenZUpdateSupport.verifyPassword(inArchive, "wrong"))
                } finally {
                    inArchive.close()
                }
            }
        }
    }

    private fun fakeInArchive(
        items: List<Map<PropID, Any?>>,
        onExtract: (IntArray?, Boolean, IArchiveExtractCallback) -> Unit = { _, _, _ -> }
    ): IInArchive {
        return Proxy.newProxyInstance(
            IInArchive::class.java.classLoader,
            arrayOf(IInArchive::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getNumberOfItems" -> items.size
                "getProperty" -> {
                    val idx = args!![0] as Int
                    val prop = args[1] as PropID
                    items[idx][prop]
                }
                "extract" -> {
                    onExtract(
                        args!![0] as IntArray?,
                        args[1] as Boolean,
                        args[2] as IArchiveExtractCallback
                    )
                    null
                }
                "close" -> null
                else -> throw UnsupportedOperationException(method.name)
            }
        } as IInArchive
    }

    @Test
    fun verifyPasswordProvidesStreamInTestModeAndFailsOnBadResult() {
        var observedMode: ExtractAskMode? = null
        var streamWasNonNull = false
        val archive = fakeInArchive(
            items = listOf(
                mapOf(PropID.ENCRYPTED to true, PropID.IS_FOLDER to false, PropID.SIZE to 16L)
            ),
            onExtract = { indices, testMode, callback ->
                assertTrue(testMode)
                assertArrayEquals(intArrayOf(0), indices)
                observedMode = ExtractAskMode.TEST
                val stream = callback.getStream(0, ExtractAskMode.TEST)
                streamWasNonNull = stream != null
                callback.prepareOperation(ExtractAskMode.TEST)
                if (stream != null) {
                    // Simulate decryption failure when stream is provided (e.g. wrong password)
                    callback.setOperationResult(ExtractOperationResult.DATAERROR)
                } else {
                    // Simulate JBinding skipping item when stream is null
                    callback.setOperationResult(ExtractOperationResult.OK)
                }
            }
        )

        assertFalse(SevenZUpdateSupport.verifyPassword(archive, "wrong"))
        assertEquals(ExtractAskMode.TEST, observedMode)
        assertTrue("getStream must return a sink for ExtractAskMode.TEST", streamWasNonNull)
    }

    @Test
    fun verifyPasswordFailsClosedWhenOnlyZeroByteOrFolderEncryptedItemsExist() {
        val dir = tempFolder.newFolder("verify_pw_zero")
        val zeroOnlyArchive = File(dir, "zero_only.7z")
        RandomAccessFile(zeroOnlyArchive, "rw").use { raf ->
            create7zArchive(
                net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream(raf),
                listOf("empty.txt" to ByteArray(0)),
                level = 0,
                solid = false,
                password = "pw!"
            )
        }
        RandomAccessFile(zeroOnlyArchive, "r").use { raf ->
            val inArchive = SevenZip.openInArchive(null, RandomAccessFileInStream(raf))
            try {
                // Whether 7-Zip marks a 0-byte item encrypted or not, if encrypted items exist without
                // any non-zero item, verifyPassword must fail closed.
                val fakeZeroEncrypted = fakeInArchive(
                    items = listOf(
                        mapOf(PropID.ENCRYPTED to true, PropID.IS_FOLDER to false, PropID.SIZE to 0L)
                    )
                )
                assertNull(SevenZUpdateSupport.pickVerificationIndex(fakeZeroEncrypted, listOf(0)))
                assertFalse(SevenZUpdateSupport.verifyPassword(fakeZeroEncrypted, "pw!"))
                assertFalse(SevenZUpdateSupport.verifyPassword(fakeZeroEncrypted, "wrong"))

                val fakeFolderOnly = fakeInArchive(
                    items = listOf(
                        mapOf(PropID.ENCRYPTED to true, PropID.IS_FOLDER to true, PropID.SIZE to 0L)
                    )
                )
                assertFalse(SevenZUpdateSupport.verifyPassword(fakeFolderOnly, "pw!"))

                if (SevenZUpdateSupport.hasEncryptedItems(inArchive)) {
                    assertFalse(SevenZUpdateSupport.verifyPassword(inArchive, "wrong"))
                }
            } finally {
                inArchive.close()
            }
        }
    }

    @Test
    fun replaceSafelyPreservesExistingBackupAndRestoresViaCopyBack() {
        val dir = tempFolder.newFolder("replace_safely")
        val original = File(dir, "archive.7z")
        val originalBytes = "original-archive-bytes".toByteArray()
        original.writeBytes(originalBytes)

        val updated = File(dir, "updated.tmp")
        val updatedBytes = "updated-archive-bytes-longer".toByteArray()
        updated.writeBytes(updatedBytes)

        // Pre-existing .backup.tmp must not be deleted or overwritten
        val existingBackup = File(dir, "archive.7z.backup.tmp")
        existingBackup.writeBytes("unrelated-backup".toByteArray())

        // Case 1: direct rename refuses, backup swap succeeds
        SevenZUpdateSupport.replaceSafely(updated, original) { src, dst ->
            if (dst == original && dst.exists()) false else src.renameTo(dst)
        }
        assertArrayEquals(updatedBytes, original.readBytes())
        assertTrue(existingBackup.exists())
        assertArrayEquals("unrelated-backup".toByteArray(), existingBackup.readBytes())

        // Short 1-char filename must not fail File.createTempFile prefix length check
        val shortOriginal = File(dir, "a").apply { writeBytes(originalBytes) }
        SevenZUpdateSupport.replaceSafely(updated, shortOriginal)
        assertArrayEquals(updatedBytes, shortOriginal.readBytes())

        // Case 2: sibling -> original fails AND backup -> original rename fails -> copy-back restores original
        original.writeBytes(originalBytes)
        try {
            SevenZUpdateSupport.replaceSafely(updated, original) { src, dst ->
                when {
                    src.name.contains(".updating.tmp") && dst == original -> false
                    src.name.contains(".backup.") && dst == original -> false
                    else -> src.renameTo(dst)
                }
            }
            fail("Expected IOException when replacement fails")
        } catch (e: IOException) {
            assertFalse(e is ArchiveBackupPreservedException)
            assertTrue("Original must be restored", original.exists())
            assertArrayEquals(originalBytes, original.readBytes())
        }

        // Case 3: replacement fails AND both rename and copy-back fail -> backup file preserved and reported
        original.writeBytes(originalBytes)
        try {
            SevenZUpdateSupport.replaceSafely(updated, original) { src, dst ->
                when {
                    src.name.contains(".updating.tmp") && dst == original -> false
                    src == original -> {
                        val moved = src.renameTo(dst)
                        if (moved) {
                            // Block both rename-back and copy-back by placing a directory at original path
                            original.mkdir()
                        }
                        moved
                    }
                    else -> false
                }
            }
            fail("Expected ArchiveBackupPreservedException")
        } catch (e: ArchiveBackupPreservedException) {
            assertTrue("Backup file must remain on disk", e.backupFile.exists())
            assertArrayEquals(originalBytes, e.backupFile.readBytes())
            assertTrue(e.message!!.contains(e.backupFile.absolutePath))
        } finally {
            original.deleteRecursively()
        }
    }

    @Test
    fun splitDeletesGeneratedVolumesWhenOriginalArchiveDeleteFails() {
        val dir = tempFolder.newFolder("split_delete_fail")
        val archive = File(dir, "sample.7z")
        archive.writeBytes(ByteArray(25_000) { (it % 251).toByte() })

        val undeletableArchive = object : File(archive.absolutePath) {
            override fun delete(): Boolean = false
        }

        try {
            SevenZVolumeSplitter.split(undeletableArchive, volumeSize = 8 * 1024L)
            fail("Expected IOException when original archive cannot be deleted")
        } catch (e: IOException) {
            assertTrue(archive.exists())
            assertFalse("Generated volumes must be cleaned up on delete failure", SevenZVolumeSplitter.hasAnyVolume(archive))
            assertEquals(listOf("sample.7z"), dir.listFiles()?.map { it.name })
        }
    }

    @Test
    fun splitZipOutputNameAvoidsPreExistingTrailingVolumeParts() {
        val dir = tempFolder.newFolder("split_zip_collision")
        // Stale incomplete sets without .zip or .z01
        val staleZ02 = File(dir, "backup.z02").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val staleZ10Upper = File(dir, "backup (1).Z10").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val chosen = ArchiveSplitZipService.resolveOutputZipFile(dir, "backup")
        assertEquals("backup (2).zip", chosen.name)

        // Simulating a failed run cleanup on the chosen base name must leave pre-existing parts intact
        File(dir, "backup (2).z01").writeBytes(byteArrayOf(7))
        ArchiveSplitZipService.cleanupSplitParts(dir, chosen.nameWithoutExtension)

        assertFalse(File(dir, "backup (2).z01").exists())
        assertTrue(staleZ02.exists())
        assertTrue(staleZ10Upper.exists())
    }
}
