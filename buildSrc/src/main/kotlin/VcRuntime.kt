import java.io.File
import java.io.RandomAccessFile

/** The part of the Visual C++ runtime that NXTCache.dll needs and a JDK does not carry. */
const val VC_RUNTIME_DLL = "msvcp140_atomic_wait.dll"

private const val VC_RUNTIME_FOLDER = "x64/Microsoft.VC143.CRT"
private const val PE_OFFSET_FIELD = 0x3CL
private const val PE_SIGNATURE = 0x0000_4550
private const val MACHINE_X64 = 0x8664

/**
 * The [VC_RUNTIME_DLL] to ship: the file [configured] names when it is set, whether or not it
 * exists, so that a wrong setting is reported and not replaced. Otherwise the newest x64 one
 * of any Visual Studio 2022 edition under [programFiles]. Null when there is none.
 */
fun findVcRuntimeDll(configured: String?, programFiles: String?): File? {
    if (configured != null) {
        return File(configured)
    }
    val editions = File(programFiles ?: return null, "Microsoft Visual Studio").folders().flatMap { it.folders() }
    return editions.flatMap { File(it, "VC/Redist/MSVC").folders() }
        .filter { File(it, "$VC_RUNTIME_FOLDER/$VC_RUNTIME_DLL").isFile }
        .maxWithOrNull { a, b -> compareVersions(a.name, b.name) }
        ?.let { File(it, "$VC_RUNTIME_FOLDER/$VC_RUNTIME_DLL") }
}

/** Why [dll] cannot go into the image, or null when it can. */
fun vcRuntimeProblem(dll: File?): String? = when {
    dll == null -> "no Visual Studio with the x64 Visual C++ runtime was found"
    !dll.isFile -> "$dll is not a file"
    !dll.name.equals(VC_RUNTIME_DLL, ignoreCase = true) -> "$dll is not named $VC_RUNTIME_DLL"
    // A copy for another processor would be found first and stop a good one from loading.
    !isX64Library(dll) -> "$dll is not a 64-bit (x64) Windows library"
    else -> null
}

private fun isX64Library(file: File): Boolean = RandomAccessFile(file, "r").use { bytes ->
    if (bytes.length() < PE_OFFSET_FIELD + Int.SIZE_BYTES) {
        return false
    }
    bytes.seek(PE_OFFSET_FIELD)
    val header = Integer.toUnsignedLong(Integer.reverseBytes(bytes.readInt()))
    if (header + Int.SIZE_BYTES + Short.SIZE_BYTES > bytes.length()) {
        return false
    }
    bytes.seek(header)
    val signature = Integer.reverseBytes(bytes.readInt())
    val machine = java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(bytes.readShort()))
    signature == PE_SIGNATURE && machine == MACHINE_X64
}

private fun File.folders(): List<File> = listFiles { file: File -> file.isDirectory }?.toList() ?: emptyList()

/** Compares dotted numbers part by part, so 14.9 comes before 14.44; other text counts as 0. */
private fun compareVersions(a: String, b: String): Int {
    val left = a.split('.').map { it.toIntOrNull() ?: 0 }
    val right = b.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(left.size, right.size)) {
        val order = (left.getOrNull(i) ?: 0).compareTo(right.getOrNull(i) ?: 0)
        if (order != 0) {
            return order
        }
    }
    return 0
}
