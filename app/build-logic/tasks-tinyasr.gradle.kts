// TinyASR 静态库交叉编译（vendored 源码在 src/main/jni/tinyasr，见该目录的 VENDORED.md）。
//
// 只在有 cargo 时编；没有就 warn + skip —— 本地开发不炸，APK 照编但没有 libtinyasr_jni.so（CMake 的
// if(EXISTS) 守卫会整段跳过目标）。CI 传 -PtinyasrRequired=true：缺 cargo、编译失败、静态库缺 C 符号
// 都直接失败，不产出「没有 TinyASR 的绿构建」。
import java.io.File

val tinyasrDir = file("src/main/jni/tinyasr")
val tinyasrLibDir = File(tinyasrDir, "lib")
val tinyasrRequired = (project.findProperty("tinyasrRequired") as String?)?.toBoolean() ?: false

// arm64-v8a 与 x86_64：社区先例只覆盖这两个；arm32 / x86 的 SIMD 内核上游支持情况不明，先不编。
// 缺库的 ABI 上 CMake 不产出 libtinyasr_jni.so，Kotlin 侧抛 UnsatisfiedLinkError（LinkageError）
// → SpeechStartProblems.runtimeMissing，不会崩。
val tinyasrTargets = listOf(
    "arm64-v8a" to "aarch64-linux-android",
    "x86_64" to "x86_64-linux-android",
)

/** 静态库里必须有的 C 符号：漏了 --features c-api 时在这里就失败，而不是等到链接报一堆未定义符号。 */
val tinyasrRequiredSymbols = listOf(
    "tinyasr_load_file", "tinyasr_session_new", "tinyasr_session_push",
    "tinyasr_session_finish", "tinyasr_session_free", "tinylid_detect",
)

fun tinyasrFail(message: String): Boolean {
    if (tinyasrRequired) throw GradleException("TinyASR: " + message)
    logger.warn("TinyASR: " + message + "（跳过；传 -PtinyasrRequired=true 可改为失败）")
    return false
}

fun tinyasrCapture(command: List<String>, workingDir: File): Pair<Int, String> {
    val builder = ProcessBuilder(command).directory(workingDir).redirectErrorStream(true)
    builder.environment()["CARGO_TERM_COLOR"] = "never"
    val process = builder.start()
    val output = process.inputStream.bufferedReader().readText()
    val code = process.waitFor()
    return code to output
}

fun tinyasrCargo(): String? {
    val candidates = buildList {
        System.getenv("CARGO")?.let(::add)
        add("cargo")
        System.getenv("CARGO_HOME")?.let { add(File(it, "bin/cargo").absolutePath) }
        add(File(System.getProperty("user.home"), ".cargo/bin/cargo").absolutePath)
    }
    for (candidate in candidates) {
        val code = runCatching { tinyasrCapture(listOf(candidate, "--version"), tinyasrDir).first }.getOrDefault(-1)
        if (code == 0) return candidate
    }
    return null
}

/** NDK 的 llvm-nm（CI 有 NDK）；没有时退回按字节找符号名。 */
fun tinyasrNdkBin(): File? {
    val ndk = System.getenv("ANDROID_NDK_HOME") ?: System.getenv("ANDROID_NDK") ?: return null
    val prebuilt = File(ndk, "toolchains/llvm/prebuilt")
    return prebuilt.listFiles()?.firstOrNull { it.isDirectory }?.let { File(it, "bin") }?.takeIf { it.isDirectory }
}

fun tinyasrHasSymbols(archive: File, ndkBin: File?): Boolean {
    val nm = ndkBin?.let { File(it, "llvm-nm") }?.takeIf { it.isFile }
    if (nm != null) {
        val result = runCatching {
            tinyasrCapture(listOf(nm.absolutePath, "--defined-only", archive.absolutePath), tinyasrDir)
        }.getOrDefault(-1 to "")
        if (result.first == 0) return tinyasrRequiredSymbols.all { result.second.contains(it) }
    }
    val text = String(archive.readBytes(), Charsets.ISO_8859_1)
    return tinyasrRequiredSymbols.all { text.contains(it) }
}

val buildTinyAsr by tasks.registering {
    description = "交叉编译 vendored tinyasr 静态库到 src/main/jni/tinyasr/lib/<abi>/libtinyasr.a"
    group = "build"
    inputs.dir(File(tinyasrDir, "src"))
    inputs.dir(File(tinyasrDir, "include"))
    inputs.file(File(tinyasrDir, "Cargo.toml"))
    outputs.dir(tinyasrLibDir)

    doLast {
        val cargo = tinyasrCargo()
        if (cargo == null) { tinyasrFail("找不到 cargo（未安装 Rust 工具链）"); return@doLast }
        if (!File(tinyasrDir, "Cargo.toml").isFile) { tinyasrFail("缺少 " + tinyasrDir + "/Cargo.toml"); return@doLast }
        val ndkBin = tinyasrNdkBin()
        for ((abi, triple) in tinyasrTargets) {
            val built = run {
                val result = tinyasrCapture(
                    listOf(cargo, "build", "--release", "--features", "c-api", "--target", triple), tinyasrDir)
                if (result.first != 0) {
                    logger.error(result.second.takeLast(4000))
                    tinyasrFail(abi + "（" + triple + "）编译失败；目标没装时先 rustup target add " + triple)
                    return@doLast
                }
                File(tinyasrDir, "target/" + triple + "/release/libtinyasr.a")
            }
            if (!built.isFile) { tinyasrFail(abi + " 没有产出 " + built); return@doLast }
            if (!tinyasrHasSymbols(built, ndkBin)) {
                tinyasrFail(abi + " 的静态库缺 C 符号（漏了 --features c-api？）"); return@doLast
            }
            val target = File(File(tinyasrLibDir, abi), "libtinyasr.a")
            target.parentFile.mkdirs()
            built.copyTo(target, overwrite = true)
            println("TinyASR: " + abi + " <- " + built + " (" + target.length() + " bytes)")
        }
    }
}

tasks.named("preBuild").configure { dependsOn(buildTinyAsr) }
