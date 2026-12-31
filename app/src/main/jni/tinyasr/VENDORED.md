# TinyASR (vendored)

上游仓库：https://github.com/dkaraush/tinyasr
固定提交（pin）：`c2e03f26442ab2e4b9e14c3919a85eede2f86d84`（2026-12-30 抓取）
许可：Apache-2.0（见同目录 `LICENSE`）。上游在 2026-12-29 的提交 `ded454fb` 之前是 GPL-3.0-or-later，
本仓库只取该提交之后的源码，与 `app/src/main/assets/NOTICE.txt` 里的署名一致。

## 为什么入库而不是 submodule / 构建期下载

- 零第三方依赖（`[dependencies]` 为空），整份源码只有几百 KB，vendoring 没有维护负担。
- 库与模型文件版本强耦合（`tinyasr_version() == 10` 读 TZF7 模型），源码和模型摘要一起 pin 才能保证
  「库能读模型」。构建期下载会让「库更新了、模型没更新」这种坏组合在 CI 里悄悄通过。
- crates.io 上的 `tinyasr 0.1.0` 发布于许可变更之前（`license = GPL-3.0-or-later`），且不保证能读当前
  TZF7 模型，因此不使用。

## 目录内容

只取上游的 `src/**`、`include/**`、`Cargo.toml`、`LICENSE`、`README.md`，**不含** 1.3 GB 的 `models/`
和 `web/`。除此之外本目录多一个 `VENDORED.md`（本文件）。上游源码一字未改。

## 构建

`app/build-logic/tasks-tinyasr.gradle.kts` 的 `buildTinyAsr` 任务对每个 ABI 交叉编译：

    cargo build --release --features c-api --target <triple>

产物 `target/<triple>/release/libtinyasr.a` 复制到 `lib/<abi>/libtinyasr.a`（两处都在 `.gitignore` 里），
再由 `app/src/main/jni/CMakeLists.txt` 链进 `libtinyasr_jni.so`。`--features c-api` 不能漏：漏了静态库里
就没有 `tinyasr_*` / `tinylid_*` 符号，CMake 链接会报一堆未定义符号（`buildTinyAsr` 自带 `llvm-nm` 断言，
在链接之前就失败）。

目前只编 `arm64-v8a` 与 `x86_64`（社区先例只覆盖这两个；arm32 / x86 的 SIMD 内核上游支持情况不明）。
缺库的 ABI 上 CMake 整段跳过、不产出 `libtinyasr_jni.so`，Kotlin 侧 `System.loadLibrary` 抛
`UnsatisfiedLinkError`（`LinkageError`）→ 现有 `SpeechStartProblems.runtimeMissing` 路径，不会崩。
