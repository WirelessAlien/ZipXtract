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

import com.wirelessalien.zipxtract.service.DamagedArchiveException
import com.wirelessalien.zipxtract.service.ExtractFailure
import com.wirelessalien.zipxtract.service.ExtractionCancelledException
import com.wirelessalien.zipxtract.service.ExtractionSupport
import com.wirelessalien.zipxtract.service.WrongPasswordException
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.SevenZipException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class ExtractionSupportTest {

    @Test
    fun classifyEncryptedDataErrorsAsWrongPassword() {
        for (r in listOf(ExtractOperationResult.DATAERROR, ExtractOperationResult.CRCERROR, ExtractOperationResult.WRONG_PASSWORD)) {
            assertEquals(ExtractFailure.WRONG_PASSWORD, ExtractionSupport.classify(r, true))
        }
    }

    @Test
    fun classifyPlainDataErrorsAsDamaged() {
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.classify(ExtractOperationResult.DATAERROR, false))
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.classify(ExtractOperationResult.CRCERROR, false))
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.classify(ExtractOperationResult.UNEXPECTED_END, true))
        assertEquals(ExtractFailure.WRONG_PASSWORD, ExtractionSupport.classify(ExtractOperationResult.WRONG_PASSWORD, false))
    }

    @Test
    fun classifyIgnoresOkAndUnsupportedMethod() {
        assertNull(ExtractionSupport.classify(ExtractOperationResult.OK, true))
        assertNull(ExtractionSupport.classify(ExtractOperationResult.UNSUPPORTEDMETHOD, true))
        assertNull(ExtractionSupport.classify(null, true))
    }

    @Test
    fun detectsTypedExceptionsInCauseChainNotMessages() {
        val wrapped = SevenZipException("HRESULT: 0x1 (FALSE). Error extracting", SevenZipException("x", ExtractionCancelledException()))
        assertTrue(ExtractionSupport.isCancelled(wrapped))
        assertEquals(ExtractFailure.WRONG_PASSWORD, ExtractionSupport.failureOf(SevenZipException("outer", WrongPasswordException())))
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.failureOf(RuntimeException(DamagedArchiveException())))
    }

    @Test
    fun messagesAloneAreNotEnough() {
        assertFalse(ExtractionSupport.isCancelled(SevenZipException("Cancelled")))
        assertNull(ExtractionSupport.failureOf(SevenZipException("WrongPasswordDetected")))
        assertFalse(ExtractionSupport.isCancelled(null))
        assertNull(ExtractionSupport.failureOf(IOException("x")))
    }

    @Test
    fun discardRemovesOnlyTheGivenDirectory() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-discard").toFile()
        try {
            val keep = File(root, "existing.txt").also { it.writeText("user data") }
            val out = File(root, "out").also { File(it, "sub").mkdirs() }
            File(out, "sub/partial.bin").writeBytes(ByteArray(10))
            ExtractionSupport.discard(out)
            assertFalse(out.exists())
            assertTrue(keep.isFile)
            ExtractionSupport.discard(out)
            ExtractionSupport.discard(null)
        } finally {
            root.deleteRecursively()
        }
    }
}

