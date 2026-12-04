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

import com.wirelessalien.zipxtract.helper.ArchiveOpenMultipart7zCallback
import com.wirelessalien.zipxtract.service.SevenZUpdateSupport
import com.wirelessalien.zipxtract.service.SevenZVolumeSplitter
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.IOutCreateCallback
import net.sf.sevenzipjbinding.IOutItem7z
import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.OutItemFactory
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream
import net.sf.sevenzipjbinding.impl.VolumedArchiveInStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.After
import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Date
import java.util.Random

/**
 * Interoperability checks against the real 7-Zip (7z.exe). The 7z side uses the desktop build of
 * 7-Zip-JBinding 16.02 (same engine as the Android library) driven with the same calls as
 * Archive7zService, ExtractArchiveService and ExtractMultipart7zService. Skipped when 7z.exe is missing.
 */
class SevenZInteropTest {

    companion object {
        private const val PW = "pass w0rd!"
        private val sevenZip: String? = listOf(
            "C:\\Program Files\\7-Zip\\7z.exe", "C:\\Program Files (x86)\\7-Zip\\7z.exe"
        ).firstOrNull { File(it).isFile }
        private val root: File by lazy {
            java.nio.file.Files.createTempDirectory("zipxtract-interop").toFile()
        }

        @AfterClass
        @JvmStatic
        fun cleanUp() {
            root.deleteRecursively()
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
    private lateinit var files: List<File>
    private val expected = mutableMapOf<String, ByteArray>()

    @After
    fun tearDown() {
        if (::work.isInitialized) work.deleteRecursively()
    }

    @Before
    fun setUp() {
        work = File(root, "t" + System.nanoTime())
        src = File(work, "src").also { it.mkdirs() }
        val rnd = Random(42)
        val text = ByteArray(40_000) { ('a' + (it % 23)).code.toByte() }
        val bin = ByteArray(300_000).also { rnd.nextBytes(it) }
        File(src, "sub").mkdirs()
        File(src, "a.txt").writeBytes(text)
        File(src, "b.bin").writeBytes(bin)
        File(src, "sub/\u00fcnic\u00f6de \u65e5\u672c.txt").writeText("hello")
        expected["a.txt"] = text
        expected["b.bin"] = bin
        expected["sub/\u00fcnic\u00f6de \u65e5\u672c.txt"] = "hello".toByteArray()
        files = listOf(File(src, "a.txt"), File(src, "sub"), File(src, "b.bin"), File(src, "sub/\u00fcnic\u00f6de \u65e5\u672c.txt"))
    }

    private fun run(vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(listOf(sevenZip!!) + args).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        return p.waitFor() to out
    }

    /** Mirrors Archive7zService.create7zFile. */
    private fun createLikeApp(
        target: File, password: String?, encryptNames: Boolean, level: Int, solid: Boolean, threads: Int
    ) {
        RandomAccessFile(target, "rw").use { raf ->
            val out = SevenZip.openOutArchive7z()
            val encryptHeaders = !password.isNullOrEmpty() && encryptNames
            if (encryptHeaders) {
                out.setLevel(level)
                out.setHeaderEncryption(true)
            } else if (solid) {
                out.setLevel(level)
            } else {
                out.setSolid(false)
            }
            out.createArchive(RandomAccessFileOutStream(raf), files.size,
                object : IOutCreateCallback<IOutItem7z>, ICryptoGetTextPassword {
                    override fun cryptoGetTextPassword(): String? = password
                    override fun setOperationResult(operationResultOk: Boolean) {}
                    override fun setTotal(total: Long) {}
                    override fun setCompleted(complete: Long) {}
                    override fun getItemInformation(index: Int, f: OutItemFactory<IOutItem7z>): IOutItem7z {
                        val item = f.createOutItem()
                        val file = files[index]
                        item.dataSize = file.length()
                        item.propertyPath = file.relativeTo(src).path.replace('\\', '/')
                        item.propertyIsDir = file.isDirectory
                        item.propertyLastModificationTime = Date(file.lastModified())
                        return item
                    }
                    override fun getStream(i: Int): ISequentialInStream =
                        RandomAccessFileInStream(RandomAccessFile(files[i], "r"))
                })
            out.close()
        }
    }

    /** Mirrors ExtractArchiveService.trySevenZip (open callback with password, extract all). */
    private fun extractLikeApp(archive: File, password: String?): Map<String, ByteArray> {
        val result = mutableMapOf<String, ByteArray>()
        RandomAccessFileInStream(RandomAccessFile(archive, "r")).use { stream ->
            val open = object : IArchiveOpenCallback, ICryptoGetTextPassword {
                override fun setTotal(files: Long?, bytes: Long?) {}
                override fun setCompleted(files: Long?, bytes: Long?) {}
                override fun cryptoGetTextPassword(): String = password ?: ""
            }
            val inArchive = SevenZip.openInArchive(null, stream, open)
            try {
                extractAll(inArchive, password, result)
            } finally {
                inArchive.close()
            }
        }
        return result
    }

    private fun extractAll(inArchive: IInArchive, password: String?, result: MutableMap<String, ByteArray>) {
        var bad: ExtractOperationResult? = null
        val cb = object : IArchiveExtractCallback, ICryptoGetTextPassword {
            var buf: ByteArrayOutputStream? = null
            var path: String? = null
            override fun getStream(index: Int, mode: ExtractAskMode?): ISequentialOutStream? {
                if (mode != ExtractAskMode.EXTRACT) return null
                path = (inArchive.getStringProperty(index, PropID.PATH) ?: "").replace("\\", "/")
                if (inArchive.getProperty(index, PropID.IS_FOLDER) == true) { buf = null; return null }
                buf = ByteArrayOutputStream()
                return ISequentialOutStream { data -> buf!!.write(data); data.size }
            }
            override fun prepareOperation(mode: ExtractAskMode?) {}
            override fun setOperationResult(r: ExtractOperationResult?) {
                if (r != ExtractOperationResult.OK) bad = r
                else buf?.let { result[path!!] = it.toByteArray() }
                buf = null
            }
            override fun setTotal(total: Long) {}
            override fun setCompleted(complete: Long) {}
            override fun cryptoGetTextPassword(): String = password ?: ""
        }
        inArchive.extract(null, false, cb)
        if (bad != null) throw SevenZipException("extract result $bad")
    }

    private fun assertContent(actual: Map<String, ByteArray>) {
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (k, v) -> assertArrayEquals(k, v, actual[k]) }
    }

    private fun listing(archive: File, pw: String?) = run("l", "-slt", "-p" + (pw ?: ""), archive.path)

    // ---- App-created archives opened by real 7-Zip ----

    @Test
    fun appCreatedArchivesOpenInSevenZip() {
        data class Case(val pw: String?, val names: Boolean, val level: Int, val solid: Boolean, val threads: Int)
        val cases = listOf(
            Case(null, true, 5, true, 2), Case(null, false, 0, false, 1), Case(null, true, 9, true, 0),
            Case(PW, false, 5, true, 2), Case(PW, true, 5, true, 2), Case(PW, true, 1, false, 0),
            Case(PW, false, 9, false, 4), Case(PW, true, 0, true, 1)
        )
        cases.forEachIndexed { i, c ->
            val archive = File(work, "app$i.7z")
            createLikeApp(archive, c.pw, c.names, c.level, c.solid, c.threads)
            val (tc, tout) = run("t", "-p" + (c.pw ?: ""), archive.path)
            assertEquals("7z t failed for $c: $tout", 0, tc)
            assertTrue(tout, tout.contains("Everything is Ok"))
            val x = File(work, "x$i")
            val (xc, xout) = run("x", "-y", "-p" + (c.pw ?: ""), "-o" + x.path, archive.path)
            assertEquals("7z x failed for $c: $xout", 0, xc)
            expected.forEach { (k, v) -> assertArrayEquals("$c $k", v, File(x, k).readBytes()) }
            if (c.pw != null) {
                val (lc, _) = run("t", "-pwrong", archive.path)
                assertNotEquals("wrong password must fail: $c", 0, lc)
                val (_, noPw) = run("l", "-slt", archive.path)
                if (c.names) {
                    assertTrue("names must be hidden without password: $noPw", !noPw.contains("a.txt"))
                } else {
                    assertTrue("names must be visible without password: $noPw", noPw.contains("a.txt"))
                }
            }
            val (_, slt) = listing(archive, c.pw)
            if (c.pw != null) assertTrue(slt, slt.contains("Encrypted = +"))
            if (c.pw != null) assertTrue("AES expected: $slt", slt.contains("7zAES"))
        }
    }

    // ---- Archives made by 7z.exe opened with the app's extract calls ----

    @Test
    fun sevenZipCreatedArchivesOpenWithAppCalls() {
        val variants = listOf(
            "plain" to listOf<String>(),
            "pw" to listOf("-p$PW"),
            "pwhe" to listOf("-p$PW", "-mhe=on"),
            "pw-store" to listOf("-p$PW", "-mx=0"),
            "pwhe-nosolid" to listOf("-p$PW", "-mhe=on", "-ms=off", "-mx=9")
        )
        for ((name, extra) in variants) {
            val archive = File(work, "w-$name.7z")
            val (c, out) = run(*(listOf("a", "-t7z", archive.path, src.path + File.separator + "*") + extra).toTypedArray())
            assertEquals(out, 0, c)
            val pw = if (extra.any { it.startsWith("-p") }) PW else null
            assertContent(extractLikeApp(archive, pw))
            if (pw != null) {
                try {
                    extractLikeApp(archive, "wrong")
                    fail("wrong password accepted for $name")
                } catch (e: SevenZipException) {
                    // expected: open or extract fails
                }
            }
        }
    }

    // ---- Split volumes ----

    private fun bigSource(): File {
        val big = File(src, "big.bin")
        big.writeBytes(ByteArray(2_000_000).also { Random(7).nextBytes(it) })
        files = files + big
        expected["big.bin"] = big.readBytes()
        return big
    }

    @Test
    fun appSplitVolumesOpenInSevenZip() {
        bigSource()
        for ((tag, pw, names) in listOf(Triple("plain", null, false), Triple("pw", PW, false), Triple("pwhe", PW, true))) {
            val archive = File(work, "split-$tag.7z")
            createLikeApp(archive, pw, names, 5, true, 2)
            val originalSize = archive.length()
            val volumes = SevenZVolumeSplitter.split(archive, 600_000)
            assertTrue(!archive.exists())
            assertEquals(originalSize, volumes.sumOf { it.length() })
            assertTrue(volumes.size >= 4)
            assertTrue(volumes.dropLast(1).all { it.length() == 600_000L })
            assertEquals("split-$tag.7z.001", volumes.first().name)
            val first = volumes.first()
            val (tc, tout) = run("t", "-p" + (pw ?: ""), first.path)
            assertEquals(tout, 0, tc)
            assertTrue(tout, tout.contains("Everything is Ok"))
            val x = File(work, "sx-$tag")
            val (xc, xout) = run("x", "-y", "-p" + (pw ?: ""), "-o" + x.path, first.path)
            assertEquals(xout, 0, xc)
            expected.forEach { (k, v) -> assertArrayEquals(k, v, File(x, k).readBytes()) }
        }
    }

    /** Mirrors ExtractMultipart7zService (volume callback, open callback with the password). */
    private fun extractMultipartLikeApp(first: File, password: String?): Map<String, ByteArray> {
        val cbVol = ArchiveOpenMultipart7zCallback(first.parentFile)
        val stream = VolumedArchiveInStream(first.name, cbVol)
        val open = object : IArchiveOpenCallback, ICryptoGetTextPassword {
            override fun setTotal(files: Long?, bytes: Long?) {}
            override fun setCompleted(files: Long?, bytes: Long?) {}
            override fun cryptoGetTextPassword(): String = password ?: ""
        }
        val inArchive = SevenZip.openInArchive(null, stream, open)
        val result = mutableMapOf<String, ByteArray>()
        try {
            extractAll(inArchive, password, result)
        } finally {
            inArchive.close()
            cbVol.close()
        }
        return result
    }

    @Test
    fun sevenZipVolumesOpenWithAppMultipartCalls() {
        bigSource()
        val archive = File(work, "vol.7z")
        val (c, out) = run("a", "-t7z", "-v600000b", archive.path, src.path + File.separator + "*")
        assertEquals(out, 0, c)
        assertTrue(File(work, "vol.7z.002").exists())
        assertContent(extractMultipartLikeApp(File(work, "vol.7z.001"), null))
        // Same volumes with a password but readable names.
        val archive2 = File(work, "volpw.7z")
        val (c2, out2) = run("a", "-t7z", "-v600000b", "-p$PW", archive2.path, src.path + File.separator + "*")
        assertEquals(out2, 0, c2)
        assertContent(extractMultipartLikeApp(File(work, "volpw.7z.001"), PW))
    }

    @Test
    fun appSplitVolumesOpenWithAppMultipartCalls() {
        bigSource()
        val archive = File(work, "av.7z")
        createLikeApp(archive, PW, false, 5, true, 2)
        val volumes = SevenZVolumeSplitter.split(archive, 600_000)
        assertContent(extractMultipartLikeApp(volumes.first(), PW))
    }

    /** Encrypted file names: app volumes and 7z.exe volumes (-mhe=on) through the app's multipart path. */
    @Test
    fun multipartWithEncryptedNames() {
        bigSource()
        val archive = File(work, "avhe.7z")
        createLikeApp(archive, PW, true, 5, true, 2)
        val volumes = SevenZVolumeSplitter.split(archive, 600_000)
        assertContent(extractMultipartLikeApp(volumes.first(), PW))
        val (c, out) = run("a", "-t7z", "-v600000b", "-p$PW", "-mhe=on", File(work, "wvhe.7z").path, src.path + File.separator + "*")
        assertEquals(out, 0, c)
        assertContent(extractMultipartLikeApp(File(work, "wvhe.7z.001"), PW))
    }
    // ---- Splitter and size parser ----

    @Test
    fun parseSizeMatchesSevenZipUnits() {
        assertEquals(100L, SevenZVolumeSplitter.parseSize("100"))
        assertEquals(100L, SevenZVolumeSplitter.parseSize("100b"))
        assertEquals(1024L, SevenZVolumeSplitter.parseSize("1k"))
        assertEquals(1024L, SevenZVolumeSplitter.parseSize("1K"))
        assertEquals(100L shl 20, SevenZVolumeSplitter.parseSize(" 100m "))
        assertEquals(4L shl 30, SevenZVolumeSplitter.parseSize("4g"))
        assertNull(SevenZVolumeSplitter.parseSize(""))
        assertNull(SevenZVolumeSplitter.parseSize(null))
        assertNull(SevenZVolumeSplitter.parseSize("0"))
        assertNull(SevenZVolumeSplitter.parseSize("-5m"))
        assertNull(SevenZVolumeSplitter.parseSize("1.5m"))
        assertNull(SevenZVolumeSplitter.parseSize("10x"))
        assertNull(SevenZVolumeSplitter.parseSize("m"))
        assertNull(SevenZVolumeSplitter.parseSize("99999999999999g"))
    }

    @Test
    fun splitKeepsOriginalWhenTooManyVolumes() {
        val f = File(work, "many.7z").also { it.writeBytes(ByteArray(2000)) }
        try {
            SevenZVolumeSplitter.split(f, 1)
            fail("expected failure")
        } catch (e: java.io.IOException) {
            assertTrue(f.exists())
            assertTrue(!SevenZVolumeSplitter.volumeFile(f, 1).exists())
        }
    }

    @Test
    fun splitKeepsOriginalOnCancel() {
        val f = File(work, "c.7z").also { it.writeBytes(ByteArray(5000)) }
        try {
            SevenZVolumeSplitter.split(f, 1000) { true }
            fail("expected failure")
        } catch (e: java.io.IOException) {
            assertEquals("Cancelled", e.message)
            assertTrue(f.exists())
            assertTrue(!SevenZVolumeSplitter.volumeFile(f, 1).exists())
        }
    }

    // ---- ZIP (zip4j AES-256, as used by the app) ----

    @Test
    fun zip4jAes256ZipOpensInSevenZip() {
        val zip = File(work, "z.zip")
        val params = ZipParameters().apply {
            compressionMethod = CompressionMethod.DEFLATE
            isEncryptFiles = true
            encryptionMethod = EncryptionMethod.AES
            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
        }
        ZipFile(zip, PW.toCharArray()).addFiles(listOf(File(src, "a.txt"), File(src, "b.bin")), params)
        val (tc, tout) = run("t", "-p$PW", zip.path)
        assertEquals(tout, 0, tc)
        assertTrue(tout, tout.contains("Everything is Ok"))
        val (_, slt) = run("l", "-slt", "-p$PW", zip.path)
        assertTrue(slt, slt.contains("Method = AES-256"))
        val (wc, _) = run("t", "-pwrong", zip.path)
        assertNotEquals(0, wc)
    }

    @Test
    fun sevenZipAes256ZipOpensWithZip4j() {
        val zip = File(work, "s.zip")
        val (c, out) = run("a", "-tzip", "-mem=AES256", "-p$PW", zip.path, File(src, "a.txt").path, File(src, "b.bin").path)
        assertEquals(out, 0, c)
        val x = File(work, "zx")
        ZipFile(zip, PW.toCharArray()).extractAll(x.path)
        assertArrayEquals(expected["a.txt"], File(x, "a.txt").readBytes())
        assertArrayEquals(expected["b.bin"], File(x, "b.bin").readBytes())
    }

    /**
     * Documents the 7-Zip-JBinding 16.02 behaviour the app works around: a setter called after
     * setHeaderEncryption(true) resets it, so file names would be readable without the password.
     */
    @Test
    fun laterSetterResetsHeaderEncryption() {
        fun create(name: String, configure: (net.sf.sevenzipjbinding.IOutCreateArchive7z) -> Unit): File {
            val archive = File(work, name)
            RandomAccessFile(archive, "rw").use { raf ->
                val out = SevenZip.openOutArchive7z()
                configure(out)
                out.createArchive(RandomAccessFileOutStream(raf), 1,
                    object : IOutCreateCallback<IOutItem7z>, ICryptoGetTextPassword {
                        override fun cryptoGetTextPassword(): String = PW
                        override fun setOperationResult(operationResultOk: Boolean) {}
                        override fun setTotal(total: Long) {}
                        override fun setCompleted(complete: Long) {}
                        override fun getItemInformation(index: Int, f: OutItemFactory<IOutItem7z>): IOutItem7z {
                            val item = f.createOutItem()
                            item.dataSize = File(src, "a.txt").length()
                            item.propertyPath = "a.txt"
                            return item
                        }
                        override fun getStream(i: Int): ISequentialInStream =
                            RandomAccessFileInStream(RandomAccessFile(File(src, "a.txt"), "r"))
                    })
                out.close()
            }
            return archive
        }
        val broken = create("reset.7z") { it.setHeaderEncryption(true); it.setThreadCount(2) }
        assertTrue(listing(broken, null).second.contains("a.txt"))
        val fixed = create("he.7z") { it.setLevel(9); it.setHeaderEncryption(true) }
        assertTrue(!listing(fixed, null).second.contains("a.txt"))
    }

    /**
     * Mirrors Update7zService: open with a password callback, connectedOutArchive7z, header encryption on,
     * remove one item and add one. Without the open callback the old code path cannot open the archive.
     */
    @Test
    fun updateArchiveWithEncryptedNames() {
        val archive = File(work, "upd.7z")
        val (c, out) = run("a", "-t7z", archive.path, src.path + File.separator + "*", "-p$PW", "-mhe=on")
        assertEquals(out, 0, c)
        // Reproduction of the old behaviour: opening without the password callback fails.
        try {
            RandomAccessFileInStream(RandomAccessFile(archive, "r")).use { SevenZip.openInArchive(null, it).close() }
            fail("opening encrypted names without password must fail")
        } catch (e: SevenZipException) {
            // expected
        }
        val added = File(work, "added.txt").also { it.writeText("added content") }
        updateLikeApp(archive, PW, added, "b.bin")
        val (tc, tout) = run("t", "-p$PW", archive.path)
        assertEquals(tout, 0, tc)
        assertTrue(tout, tout.contains("Everything is Ok"))
        val (_, noPw) = run("l", "-slt", archive.path)
        assertTrue("names must stay hidden: $noPw", !noPw.contains("a.txt") && !noPw.contains("added.txt"))
        val (_, slt) = listing(archive, PW)
        assertTrue(slt, slt.contains("added.txt") && slt.contains("a.txt") && !slt.contains("b.bin") && slt.contains("7zAES"))
        val x = File(work, "xupd")
        assertEquals(0, run("x", "-y", "-p$PW", "-o" + x.path, archive.path).first)
        assertEquals("added content", File(x, "added.txt").readText())
        assertArrayEquals(expected["a.txt"], File(x, "a.txt").readBytes())
    }
    /**
     * Mirrors Update7zService.update7zFile: open with a password callback, check the password, connectedOutArchive7z,
     * header encryption only when the names were encrypted, remove one item and add one, then replace the archive safely.
     */
    private fun updateLikeApp(archive: File, password: String?, added: File?, removeName: String?) {
        val tmp = File(work, "upd-" + System.nanoTime() + ".tmp")
        val inStream = RandomAccessFileInStream(RandomAccessFile(archive, "r"))
        try {
            var headerEncrypted = false
            val open = object : IArchiveOpenCallback, ICryptoGetTextPassword {
                override fun setTotal(files: Long?, bytes: Long?) {}
                override fun setCompleted(files: Long?, bytes: Long?) {}
                override fun cryptoGetTextPassword(): String? {
                    headerEncrypted = true
                    return password
                }
            }
            val inArchive = SevenZip.openInArchive(null, inStream, open)
            try {
                if (SevenZUpdateSupport.hasEncryptedItems(inArchive)) {
                    if (password == null) throw java.io.IOException("Password required to update this archive")
                    if (!SevenZUpdateSupport.verifyPassword(inArchive, password)) throw java.io.IOException("Wrong password")
                }
                val removeIndex = removeName?.let { name ->
                    (0 until inArchive.numberOfItems).first {
                        (inArchive.getProperty(it, PropID.PATH) as String).replace("\\", "/") == name
                    }
                }
                val updatePassword = SevenZUpdateSupport.effectivePassword(
                    password, SevenZUpdateSupport.hasEncryptedItems(inArchive), headerEncrypted
                )
                val outArchive = inArchive.connectedOutArchive7z
                if (headerEncrypted && updatePassword != null) outArchive.setHeaderEncryption(true)
                val kept = inArchive.numberOfItems - (if (removeIndex != null) 1 else 0)
                val total = kept + (if (added != null) 1 else 0)
                val outStream = RandomAccessFileOutStream(RandomAccessFile(tmp, "rw"))
                try {
                    outArchive.updateItems(outStream, total, object : IOutCreateCallback<IOutItem7z>, ICryptoGetTextPassword {
                        override fun cryptoGetTextPassword(): String? = updatePassword
                        override fun setOperationResult(operationResultOk: Boolean) {}
                        override fun setTotal(total: Long) {}
                        override fun setCompleted(complete: Long) {}
                        override fun getItemInformation(index: Int, f: OutItemFactory<IOutItem7z>): IOutItem7z {
                            if (index >= kept) {
                                val item = f.createOutItem()
                                item.propertyPath = added!!.name
                                item.dataSize = added.length()
                                item.propertyLastModificationTime = Date(added.lastModified())
                                return item
                            }
                            return f.createOutItem(if (removeIndex != null && index >= removeIndex) index + 1 else index)
                        }
                        override fun getStream(index: Int): ISequentialInStream? =
                            if (index >= kept) RandomAccessFileInStream(RandomAccessFile(added!!, "r")) else null
                    })
                } finally {
                    outStream.close()
                }
            } finally {
                inArchive.close()
            }
        } finally {
            inStream.close()
        }
        SevenZUpdateSupport.replaceSafely(tmp, archive)
        tmp.delete()
    }

    @Test
    fun updatePlainArchiveStaysPlain() {
        val archive = File(work, "plain.7z")
        assertEquals(0, run("a", "-t7z", archive.path, src.path + File.separator + "*").first)
        val added = File(work, "added.txt").also { it.writeText("added content") }
        updateLikeApp(archive, null, added, "b.bin")
        val (tc, tout) = run("t", archive.path)
        assertEquals(tout, 0, tc)
        val (_, slt) = listing(archive, null)
        assertTrue(slt, slt.contains("added.txt") && !slt.contains("b.bin"))
        assertTrue("no item may be encrypted: $slt", !slt.contains("Encrypted = +") && !slt.contains("7zAES"))
    }

    @Test
    fun updatePlainArchiveIgnoresStalePassword() {
        val archive = File(work, "plain-stale.7z")
        assertEquals(0, run("a", "-t7z", archive.path, src.path + File.separator + "*").first)
        val added = File(work, "added.txt").also { it.writeText("added content") }
        // A password remembered from an earlier archive must not encrypt the new item of this plain archive.
        updateLikeApp(archive, PW, added, "b.bin")
        val (tc, tout) = run("t", archive.path)
        assertEquals(tout, 0, tc)
        val (_, slt) = listing(archive, null)
        assertTrue(slt, slt.contains("added.txt") && !slt.contains("b.bin"))
        assertTrue("no item may be encrypted: $slt", !slt.contains("Encrypted = +") && !slt.contains("7zAES"))
    }

    @Test
    fun updateDataOnlyEncryptedArchiveKeepsOnePassword() {
        val archive = File(work, "dataonly.7z")
        assertEquals(0, run("a", "-t7z", "-p$PW", archive.path, src.path + File.separator + "*").first)
        val before = archive.readBytes()
        val added = File(work, "added.txt").also { it.writeText("added content") }
        try {
            updateLikeApp(archive, null, added, null)
            fail("an encrypted archive must not be updated without the password")
        } catch (e: java.io.IOException) {
            assertArrayEquals(before, archive.readBytes())
        }
        try {
            updateLikeApp(archive, "wrong", added, null)
            fail("a wrong password must not be accepted")
        } catch (e: java.io.IOException) {
            assertArrayEquals(before, archive.readBytes())
        }
        updateLikeApp(archive, PW, added, "b.bin")
        val (tc, tout) = run("t", "-p$PW", archive.path)
        assertEquals(tout, 0, tc)
        // File names stay readable (they were not encrypted) and all items use the original password.
        val (_, noPw) = run("l", "-slt", archive.path)
        assertTrue(noPw, noPw.contains("added.txt") && noPw.contains("a.txt") && !noPw.contains("b.bin"))
        val (_, slt) = listing(archive, PW)
        assertEquals(slt, 3, Regex("Encrypted = \\+").findAll(slt).count())
        val x = File(work, "xdata")
        assertEquals(0, run("x", "-y", "-p$PW", "-o" + x.path, archive.path).first)
        assertEquals("added content", File(x, "added.txt").readText())
    }

    @Test
    fun replaceSafelyReplacesAndKeepsOriginalOnFailure() {
        val original = File(work, "orig.7z").also { it.writeBytes(ByteArray(5000) { 1 }) }
        val updated = File(work, "new.tmp").also { it.writeBytes(ByteArray(7000) { 2 }) }
        SevenZUpdateSupport.replaceSafely(updated, original)
        assertArrayEquals(updated.readBytes(), original.readBytes())
        assertTrue(work.listFiles()!!.none { it.name.endsWith(".updating.tmp") || it.name.endsWith(".backup.tmp") })
        val before = original.readBytes()
        try {
            SevenZUpdateSupport.replaceSafely(File(work, "missing.tmp"), original)
            fail("expected failure")
        } catch (e: java.io.IOException) {
            assertArrayEquals(before, original.readBytes())
            assertTrue(work.listFiles()!!.none { it.name.endsWith(".updating.tmp") || it.name.endsWith(".backup.tmp") })
        }
    }
    /** Mirrors Archive7zService: level is effective for solid archives, non-solid flag otherwise. */
    @Test
    fun levelAndSolidAreEffectiveWithoutEncryptedNames() {
        fun slt(name: String, level: Int, solid: Boolean): String {
            val f = File(work, name)
            createLikeApp(f, null, false, level, solid, 0)
            return listing(f, null).second
        }
        assertTrue(slt("lv0.7z", 0, true).contains("Method = Copy"))
        val lv1 = slt("lv1.7z", 1, true)
        assertTrue(lv1, lv1.contains("Method = LZMA2:16"))
        val lv9 = slt("lv9.7z", 9, true)
        assertTrue(lv9, lv9.contains("Method = LZMA2:") && lv9.contains("Solid = +"))
        val ns = slt("nonsolid.7z", 5, false)
        assertTrue(ns, ns.contains("Solid = -") && !ns.contains("Blocks = 1"))
    }
}