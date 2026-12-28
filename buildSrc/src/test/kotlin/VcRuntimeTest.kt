import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VcRuntimeTest {

    @TempDir
    lateinit var programFiles: File

    /** The least of a Windows library: the two signatures and the processor. */
    private fun library(file: File, machine: Int): File {
        file.parentFile.mkdirs()
        val bytes = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x3C, 64).putInt(64, 0x4550).putShort(68, machine.toShort())
        file.writeBytes(bytes.array())
        return file
    }

    private fun installed(edition: String, version: String, folder: String = "x64/Microsoft.VC143.CRT"): File =
        library(
            File(programFiles, "Microsoft Visual Studio/2022/$edition/VC/Redist/MSVC/$version/$folder/$VC_RUNTIME_DLL"),
            0x8664,
        )

    @Test
    fun theNewestVersionOfAnyEditionIsFound() {
        installed("BuildTools", "14.9.1")
        val newest = installed("Community", "14.44.35112")
        installed("Professional", "14.38.33130")
        assertEquals(newest, findVcRuntimeDll(null, programFiles.path))
    }

    @Test
    fun otherProcessorsAndToolsetsAreNotFound() {
        installed("Community", "14.44.35112", "x86/Microsoft.VC143.CRT")
        installed("Community", "14.44.35112", "onecore/x64/Microsoft.VC143.CRT")
        installed("Community", "14.29.30133", "x64/Microsoft.VC142.CRT")
        assertNull(findVcRuntimeDll(null, programFiles.path))
        assertNull(findVcRuntimeDll(null, null))
    }

    @Test
    fun aConfiguredFileWinsEvenWhenItIsWrong() {
        installed("Community", "14.44.35112")
        val wrong = File(programFiles, "missing/$VC_RUNTIME_DLL")
        assertEquals(wrong, findVcRuntimeDll(wrong.path, programFiles.path))
        assertTrue(vcRuntimeProblem(wrong)!!.contains("is not a file"))
    }

    @Test
    fun onlyAnX64LibraryOfThatNameIsAccepted() {
        assertNull(vcRuntimeProblem(library(File(programFiles, "good/$VC_RUNTIME_DLL"), 0x8664)))
        assertTrue(vcRuntimeProblem(library(File(programFiles, "x86/$VC_RUNTIME_DLL"), 0x14C))!!.contains("x64"))
        assertTrue(vcRuntimeProblem(library(File(programFiles, "a/other.dll"), 0x8664))!!.contains("not named"))
        val text = File(programFiles, "text/$VC_RUNTIME_DLL").apply { parentFile.mkdirs(); writeText("not a library") }
        assertTrue(vcRuntimeProblem(text)!!.contains("x64"))
        assertTrue(vcRuntimeProblem(null)!!.contains("no Visual Studio"))
    }
}
