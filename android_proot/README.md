# android_proot — BiliLearn 的 proot 套壳

把 `bilibili_learning_bot` 这个 Flask 项目原样塞进 APK，**用户侧零编译**。

## 为什么是 proot，不是原生 Termux

原生 Termux 是 bionic libc，PyPI 上的 wheel 几乎都是 manylinux（glibc），所以那批原生扩展
（aiohttp、lxml、Pillow、PyYAML、pycryptodomex、Brotli、psutil、MarkupSafe、pydantic-core）
只能现场编译，机器上还得有 clang/make/libyaml。

proot 里跑一个 Debian rootfs 就直接是 glibc，**这些包全都有现成的 manylinux aarch64 wheel**，
`pip install` 走完即可，一个编译器都不需要。rootfs 在 CI 里构建时就把依赖预装好了，
APK 装完首次启动只是解压，连 pip 都不会跑。

## Android 10+ 的 W^X 限制怎么绕

Android 10 起，`targetSdk >= 29` 的应用**不能 execve 自己数据目录里的文件**。proot 常规用法
是把 proot 和 loader 都放在数据目录，在这里会直接失败。

绕过方式是：让能被执行的两个文件都来自 `nativeLibraryDir`
（`/data/app/<pkg>/lib/<abi>/`，系统在安装时从 APK 解出来的，带 `apk_data_file` 上下文，允许执行）：

| 文件 | 来源 | 作用 |
| --- | --- | --- |
| `libproot.so` | termux proot .deb | proot 主程序 |
| `libproot_loader.so` | termux proot .deb 的 `libexec/proot/loader` | 通过 `PROOT_LOADER` 指定 |
| `libtalloc.so` | termux libtalloc .deb | proot 依赖 |
| `libandroid_shmem.so` | termux libandroid-shmem .deb | proot 依赖 |

rootfs 里的 `python3` **不需要可执行位**：proot 的 loader 是把目标 ELF `mmap` 进来再跳转
entry point（见 `proot/src/loader/loader.c`），不走 `execve`，只要读权限就够。

配套的两个必须项：

- `packaging { jniLibs { useLegacyPackaging = true } }` —— 否则 .so 留在 APK 里不落地
- `PROOT_LOADER` / `PROOT_TMP_DIR` 环境变量显式指定

## 目录结构

```
android_proot/
├── app/src/
│   ├── arm64/assets/rootfs.bin     # Debian arm64 rootfs（CI/本地构建产物，不进 git）
│   ├── x64/assets/rootfs.bin       # 同上，x86_64 版（给模拟器）
│   ├── main/assets-common/
│   │   └── bililearn-src.bin       # python 源码（构建时打包，已做 ES5 降级）
│   ├── main/jniLibs/<abi>/         # 四个 proot 相关 .so
│   └── main/java/com/bililearn/proot/
│       ├── Proot.kt                # 安装与命令行组装
│       ├── TarExtractor.kt         # 极简 tar 解包（不引第三方库）
│       ├── PyService.kt            # 前台服务，持有 python 进程
│       └── MainActivity.kt         # WebView + 启动状态页
├── tools/                          # rootfs 构建、proot 加工、资源放置
└── keystore/                       # release 签名（git 忽略，自备）
```

## 两个 flavor

rootfs 各 300MB，合在一起 APK 会到 600MB，所以按架构拆包：

| flavor | 产物 | 用在 |
| --- | --- | --- |
| `arm64` | `app-arm64-debug.apk` | 真机 |
| `x64` | `app-x64-debug.apk` | x86_64 模拟器 |

```bash
./gradlew :app:assembleArm64Debug    # 真机
./gradlew :app:assembleX64Debug      # 模拟器
```

## 老 WebView 兼容

面板自己内联的 JS 是干净的，但 5 个第三方库用了可选链 `?.`：
`chart.umd.min.js`、`diary.js`、`lucide.js`、`d3.js`、`markmap-lib.js`。

安卓 7 自带的 WebView 是 Chrome 55，解析不了 `?.`，整个脚本会直接 SyntaxError 白屏。
构建时用 Babel 把它们降级到 ES5（`babel/es5-shim.js`），只动这 5 个文件。

## 构建

```bash
# 1. 准备 rootfs（wsl 内，需要 debootstrap + qemu-user-static）
bash tools/build-rootfs.sh arm64
bash tools/build-rootfs.sh amd64

# 2. 取并改造 proot 二进制
bash tools/fetch-proot.sh
bash tools/patch-proot.sh

# 3. 打包源码（ES5 降级 + tar）
bash tools/stage-src.sh
node ../babel/es5-shim.js ../.srcstage ../.srcstage
bash tools/pack-src.sh

# 4. 放资源 + 编译
bash tools/place-assets.sh
export JAVA_HOME="C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot"
./gradlew.bat :app:assembleArm64Debug
```

## 验证结果（2026-12-13，安卓 7.1.2 真机 API 25）

已跑通的真实链路：

```
APK 安装
  └─ 系统把 jniLibs 解到 /data/app/<pkg>/lib/arm64/   ← 可执行区
首次启动
  ├─ 解压 assets/rootfs-arm64.bin (824MB → 磁盘, gzip+tar)
  ├─ 解压 assets/bililearn-src.bin → rootfs/opt/bililearn
  └─ execve(/data/app/.../lib/arm64/libproot.so)
        ├─ PROOT_LOADER=/data/app/.../lib/arm64/libproot_loader.so
        ├─ loader mmap rootfs/usr/bin/python3 并跳转    ← 不经过 execve
        └─ python3 web_panel.py
              └─ Flask 127.0.0.1:18083  →  WebView
```

实测证据：

- `ps` 里能看到 `/data/app/com.bililearn.proot.debug-1/lib/arm64/libproot.so` 在跑
  —— 这是 W^X 绕过成立的直接证明
- `/api/health` 返回 `{"ok":true,"psutil_available":true,...}` —— 原生 wheel 正常加载
- 面板页面在 WebView 里完整渲染（响应式布局、中文字体、主题切换都正常）

根文件系统里 8 个原生扩展逐个 import 通过：
`aiohttp / lxml / PIL / yaml / pydantic_core / brotli / psutil / markupsafe`

体积：rootfs 824MB → tar.gz 299MB → APK 304MB。

## 踩过的坑（都是真踩的）

1. **GNU tar 长文件名**：超过 100 字节的路径会用 `L` 类型条目。最初的解析器先把
   `gnuLongName` 置空再用它，导致所有长路径被截断（`pydantic_core....so` 变成 `...gnu.`），
   Python 报 `cannot import name 'ArgsKwargs'`。
2. **目录/文件同名冲突**：tar 里偶尔先落文件后落同名目录，解压时要先清掉阻碍。
3. **`Process.isAlive()`**：Java 8 API，安卓 7 的 runtime 没有，要用
   `exitValue()` 抛 `IllegalThreadStateException` 判断。
4. **`java.nio.file`**：API 26+ 才有，minSdk 24 不能用。软链接改用 toybox 的 `/system/bin/ln`
   （安卓 6 起就有）批量建。
5. **zip 打包 OOM**：824MB 的 rootfs 用 `zip` 会吃 6GB 内存被 kill。改成 `tar | gzip -1` 流式压缩。
6. **assets 二次解压**：`aapt` 看到 `.tar.gz` 会当成 tar 处理并解压进 APK。
   扩展名改成 `.bin` 并在 `noCompress` 里声明，才会原样存储。
7. **StateFlow 覆盖**：`@Volatile var state = MutableStateFlow(...)` 在 Service 创建时被替换，
   Activity 早先订阅的旧对象收不到更新。改成 companion 里的单例 flow。

## 构建

```bash
# 1. 准备 rootfs（wsl 内，需要 qemu-user-static 跑 arm64 的 apt/pip）
bash tools/build-rootfs.sh arm64

# 2. 打包源码
bash tools/pack-src.sh

# 3. 编译 APK
export JAVA_HOME="C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot"
./gradlew.bat :app:assembleDebug
```

## 已知限制

- 首次启动要解压 300MB 的 rootfs，中低端机大概 1~3 分钟，期间有进度显示。
- proot 走 ptrace，有 5~20% 的 syscall 开销。这是网络 IO 型应用，基本无感。
- 只做了 arm64-v8a 和 x86_64。
- 面板前端用了可选链，需要 Chrome 80+ 的 WebView。实测那台安卓 7 渲染正常，
  但其他老旧机器上要先在 Play 商店更新 WebView。
