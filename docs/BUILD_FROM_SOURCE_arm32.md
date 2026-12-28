# Operit 1 ARM32 (armeabi-v7a) — 從源碼自行建置指南

> 適用版本：v1.12.2+2-arm32-r2（versionCode 68）
> 本文件隨源碼包發佈；對應 commit 與 CI 驗證運行編號見 release 頁註記。
> CI 已實證：本源碼樹可從零完整編譯出 arm32 APK（發佈源碼包即該次編譯所用樹）。

## 0. 兩種取得方式

| 方式 | terminal/ 模組 | 說明 |
|---|---|---|
| 源碼包 zip（release 資產） | **已內建** | 解壓即用，無需子模組操作 |
| git clone | 需初始化 | `git submodule update --init --depth 1 terminal` |

terminal/ 為 git 子模組（sageweijap/OperitTerminalCore）；zip 源碼包已將其內容物一併打包。

## 1. 環境需求

| 組件 | 版本 |
|---|---|
| OS | Linux（CI 用 Ubuntu 24.04；`gradle.properties` 的 aapt2 覆寫路徑為 Linux 慣例，其他平台需自行調整或改用 WSL） |
| JDK | 21（Temurin 實證） |
| Android SDK | platform-tools、platforms;android-34、platforms;android-36、build-tools;34.0.0、build-tools;35.0.0 |
| Android NDK | 25.1.8937393 |
| CMake | 3.22.1（SDK manager 版本） |
| Node.js | 22（pnpm 10.34.5 由步驟安裝） |
| Rust | 1.88.0 + target `armv7-linux-androideabi`（用於 liboperit_ripgrep.so） |

## 2. 建置步驟（與 CI 步驟一一對應）

```bash
# 0)（僅 git clone 方式）初始化 terminal 子模組
git submodule update --init --depth 1 terminal

# 1) 原生依賴歸檔下載與佈置（外部 CMake 依賴源碼）
bash ci/script/download_android_dependencies.sh full manual-deps
python3 ci/script/prepare_android_dependencies.py --profile full --archives manual-deps --repository .

# 2) 32 位預編譯庫已在 git 內（prepare 會重置 jniLibs，故需恢復）
git checkout -- app/src/main/jniLibs/armeabi-v7a/   # zip 用戶可跳過
ls app/src/main/jniLibs/armeabi-v7a | wc -l         # 應 ≥ 33

# 3) ripgrep 原生庫（armv7 交叉編譯）
rustup toolchain install 1.88.0 --profile minimal
rustup target add --toolchain 1.88.0 armv7-linux-androideabi
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/25.1.8937393"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi26-clang"
cargo +1.88.0 build --manifest-path tools/native_ripgrep/Cargo.toml --release --target armv7-linux-androideabi --locked
install -Dm755 tools/native_ripgrep/target/armv7-linux-androideabi/release/liboperit_ripgrep.so app/src/main/jniLibs/armeabi-v7a/liboperit_ripgrep.so

# 4) 前端資產（三處 package-lock 均隨源碼提供）
npm install -g pnpm@10.34.5
npm ci --no-audit --no-fund
npm --prefix web-chat ci --no-audit --no-fund
npm --prefix annual-report ci --no-audit --no-fund
npm run build:webchat
npm run build:annualreport
npm run build:examples:github
python3 tools/example_packages/sync_example_packages.py --no-hot-reload

# 5) SDK 路徑與除錯簽名
echo "sdk.dir=$ANDROID_HOME" > local.properties
mkdir -p ~/.android && cp ci/keystore/debug.keystore ~/.android/debug.keystore

# 6) AAPT2 覆寫（Linux；對應 gradle.properties 的 android.aapt2FromMavenOverride）
mkdir -p /opt/android-tools
install -m755 "$ANDROID_HOME/build-tools/35.0.0/aapt2" /opt/android-tools/aapt2

# 7) 編譯
./gradlew assembleDebug -Poperit.abis=armeabi-v7a --stacktrace --no-daemon
```

## 3. 產出

- `app/build/outputs/apk/debug/app-debug.apk`（armeabi-v7a；versionName `1.12.2+2-armeabi-v7a`）

## 4. 常見問題

- 首次 gradle 配置會聯網下載依賴；離線環境請先完成步驟 1
- 構建記憶體建議 ≥4GB heap（參考 CI 的 `GRADLE_OPTS`）
- sherpa-onnx 引擎為官方 1.13.2 預編譯二進制（已入 git，無需自行編譯）；CI 另有 JNI 導出覆蓋 gate 可自行執行驗證
