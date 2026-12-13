# android_proot — 把 BiliLearn 面板装进 APK

把 `bilibili_learning_bot` 这个 Flask 面板原样装进 Android 应用，**用户侧零编译**。

---

## 一、为什么是 proot，不是原生 Termux

原生 Termux 跑的是 bionic libc，而 PyPI 上的 wheel 几乎都是 manylinux（glibc）。
这个项目的原生扩展有九个：`aiohttp`、`lxml`、`Pillow`、`PyYAML`、`pycryptodomex`、
`Brotli`、`psutil`、`MarkupSafe`、`pydantic-core`。

在 Termux 里它们只能现场编译，用户机器上还得有 clang / make / libyaml —— 这就是
「一堆 wheel 得自己编」的根源。

proot 里跑一个 Debian rootfs，直接就是 glibc。上面这些**全都有现成的
manylinux aarch64 wheel**，`pip install` 走完即可，一个编译器都不需要。

实测九个模块逐个 import 通过：

```
OK aiohttp   OK lxml    OK PIL     OK yaml    OK pydantic_core
OK brotli    OK psutil  OK markupsafe
```

依赖里唯一没有 wheel 的是 `qrcode-terminal`，纯 Python 源码包，
setuptools 打个包就行，不涉及编译。

---

## 二、Android 10+ 的 W^X 限制怎么绕

Android 10 起，`targetSdk >= 29` 的应用**不能 `execve` 自己数据目录里的文件**。
（官方原文：[Removed execute permission for app home directory](https://developer.android.google.cn/about/versions/10/behavior-changes-10)

> Untrusted apps that target Android 10 cannot invoke `execve()` directly on
> files within the app's home directory.

proot 的常规用法是把 proot 和 loader 都放在数据目录，在这里会直接失败。

绕过办法是：让**确实需要被执行**的文件都来自 `nativeLibraryDir`
（`/data/app/<pkg>/lib/<abi>/`，安装时由系统从 APK 解出来，带 `apk_data_file`
上下文，允许执行）：

| 文件 | 来源 | 作用 |
| --- | --- | --- |
| `libproot.so` | termux proot .deb | proot 主程序 |
| `libproot_loader.so` | 同上的 `libexec/proot/loader` | 通过 `PROOT_LOADER` 指定 |
| `libtalloc.so` | termux libtalloc .deb | proot 依赖 |
| `libandroid_shmem.so` | termux libandroid-shmem .deb | proot 依赖 |

rootfs 里的 `python3` **不需要可执行位**。原因在 proot 源码里：
`src/loader/loader.c` 对 guest 二进制是逐段 `mmap` 再 `BRANCH` 跳到 entry point，
**不经过 `execve`**。内核只检查读权限。

实测证据（安卓 7.1.2 真机）：

```
$ ps | grep libproot
u0_a109  /data/app/com.bililearn.proot.debug-1/lib/arm64/libproot.so
```

配套的两个必须项：

- `packaging { jniLibs { useLegacyPackaging = true } }` —— 否则 `.so` 留在 APK 里不落地
- `PROOT_LOADER` / `PROOT_TMP_DIR` 环境变量显式指定

---

## 三、目录结构

```
android_proot/
├── app/src/
│   ├── arm64/assets/rootfs.bin     # Debian arm64 根文件系统（构建产物，不进 git）
│   ├── x64/assets/rootfs.bin       # 同上，x86_64 版（模拟器用）
│   ├── main/assets-common/
│   │   └── bililearn-src.bin       # Python 源码包（构建时生成，已做 ES5 降级）
│   ├── main/jniLibs/<abi>/         # 四个 proot 相关 .so
│   └── main/java/com/bililearn/proot/
│       ├── Proot.kt                # 安装、源码同步、命令行组装
│       ├── TarExtractor.kt         # 极简 tar 解包（不引第三方库）
│       ├── WebViewProbe.kt         # 系统 WebView 版本探测
│       ├── ModuleInstaller.kt      # 可选模块按需安装
│       ├── PyService.kt            # 前台服务，持有 python 进程
│       └── MainActivity.kt         # WebView + 启动状态页
├── tools/                          # 构建脚本
└── keystore/                       # release 签名（git 忽略，自备）
```

运行时布局（设备上）：

```
/data/data/<pkg>/
├── files/
│   ├── rootfs/                     # 解出来的 Debian
│   │   └── opt/bililearn/          # Python 源码在这里
│   └── data/                       # 用户数据，bind 成 proot 里的 /root
└── app_webview/                    # WebView 的 cookie / localStorage
```

---

## 四、两个 flavor

rootfs 各 300MB，合在一起 APK 会到 600MB，所以按架构拆包：

| flavor | 产物 | 用在 |
| --- | --- | --- |
| `arm64` | `app-arm64-*.apk` | 真机（绝大多数手机） |
| `x64` | `app-x64-*.apk` | x86_64 模拟器 |

```bash
./gradlew :app:assembleArm64Debug    # 真机
./gradlew :app:assembleX64Debug      # 模拟器
```

---

## 五、Python 更新后，怎么更新 APK

这是本节的重点。分三种情况，代价差很多。

### 5.1 只改了 Python 代码（最常见）

比如改了 `services/` 里的逻辑、调了 `web_panel.py` 的文案。
**不需要重建 rootfs**，因为依赖没变。

```bash
cd android_proot

# 1. 重新打包源码（含 ES5 降级）
bash tools/stage-src.sh
node ../babel/es5-shim.js ../.srcstage ../.srcstage
bash tools/pack-src.sh

# 2. 放进对应位置（注意放源码是 assets-common，不是 arm64/assets）
cp ../rootfs/bililearn-src.tar.gz app/src/main/assets-common/bililearn-src.bin

# 3. 编译
export JAVA_HOME="C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot"
./gradlew.bat :app:assembleArm64Debug
```

整个流程大约一分钟，产出的 APK 还是 300MB（因为要捎带 rootfs），
但**用户升级后只解压 1.8MB 的源码，不会重解 300MB 的镜像**。

这一点靠 `Proot.kt` 里的版本戳保证：构建时把源码包的 SHA-256 前 8 位写进
`BuildConfig.SRC_VERSION`，应用启动时对不上一就只重解源码目录，
rootfs 原封不动。

### 5.2 依赖变了（requirements.txt 有增删改）

这就**必须重建 rootfs**，因为 wheel 要装进镜像里。

```bash
# 在 WSL 里跑（需要 debootstrap + qemu-user-static 跑 arm64 的 apt/pip）
bash tools/build-rootfs.sh arm64      # 约 15~25 分钟
bash tools/pack-rootfs.sh arm64       # 约 3 分钟，824MB -> ~300MB
bash tools/place-assets.sh            # 把两个 rootfs + 源码 + so 一起放好
./gradlew.bat :app:assembleArm64Debug
```

`build-rootfs.sh` 会跑一遍原生模块的 import 检查，有模块加载失败会直接打出来。

### 5.3 proot 本体或 loader 变了（极少见）

termux 升级了 proot 包才需要：

```bash
bash tools/fetch-proot.sh    # 从 termux 仓库拉 .deb
bash tools/patch-proot.sh    # 改 rpath / NEEDED，产出 out_aarch64 和 out_x86_64
bash tools/place-assets.sh
```

`patch-proot.sh` 做两件事：把 `rpath` 改成 `$ORIGIN`（和可执行文件同目录找库），
把 `NEEDED` 里的 `libtalloc.so.2` 改成 `libtalloc.so`（jniLibs 只接受 `lib*.so` 命名）。

### 5.4 版本号

改了东西记得动 `app/build.gradle.kts` 里的 `versionCode`，
否则覆盖安装会被系统拒绝（或者用户装上了但看到的还是旧代码，取决于源码戳是否变化）。

---

## 六、发布：推源码和预编译产物

### 6.1 仓库里该进 git 什么

**进 git**：全部源码、Gradle 配置、`tools/` 脚本、图标、本 README。

**不进 git**（`.gitignore` 已配好）：

```
app/src/arm64/assets/rootfs.bin      300MB
app/src/x64/assets/rootfs.bin        327MB
app/src/main/assets-common/bililearn-src.bin
app/src/main/jniLibs/*/*.so
keystore/
```

这些都由 CI 或本地脚本重新生成。仓库里只有占位的 `.gitkeep`。

### 6.2 CI 产出

`.github/workflows/build-apk.yml` 分两个 job：

1. `rootfs` —— 用 debootstrap + qemu 构建 arm64 rootfs，打包源码，上传成 artifact
2. `apk` —— 下载 artifact、拉 proot 二进制并改造、放资源、编 APK，上传 artifact

在 Actions 页面下载 `apk` artifact 就是可安装的包。

### 6.3 预编译产物放哪

两个选择：

- **GitHub Releases**（推荐）：给 tag 打一个 release，把 APK 挂上去。
  300MB 的单文件对 Release 来说没问题，下载也方便。
- **artifact**：CI 每次运行都留一份，保留 7 天，适合自己临时取。

不要提交进 git —— 仓库会长到几个 GB，clone 会变得非常慢。

### 6.4 签名

release 包需要 keystore。本地路径 `android_proot/keystore/bililearn-release.jks`，
或者用环境变量覆盖：

```
BILILEARN_KEYSTORE           keystore 路径
BILILEARN_KEYSTORE_PASSWORD  密码
BILILEARN_KEY_ALIAS          别名
BILILEARN_KEY_PASSWORD       密钥密码
```

**证书丢了就无法覆盖安装已有版本**，只能卸载重装（会丢用户数据）。记得备份。

---

## 七、老 WebView 的兼容

出现过两个独立的坑：

### 7.1 JS 语法

面板自己内联的 JS 是干净的，但有 5 个第三方库用了可选链 `?.`：
`chart.umd.min.js`、`diary.js`、`lucide.js`、`d3.js`、`markmap-lib.js`。

安卓 7 自带的 WebView 是 Chrome 55，解析不了 `?.`，整个脚本直接
`SyntaxError` 白屏。构建时用 Babel（`babel/es5-shim.js`）把这 5 个文件
降到 ES5，只动这几个，不碰业务代码。

### 7.2 cookie 存不住

Chrome 55 的 WebView 会**丢弃 `Set-Cookie`**，`app_webview/Cookies` 数据库里
就是 0 行。表现是点完免责声明确认又跳回去，无限循环。

这个问题在应用层修不了（不是配置问题，是内核行为）。所以启动时探测
WebView 版本（`WebViewProbe.kt`），低于 **Chrome 80** 就不再进 WebView，
改为提示页：

- 当前版本号 + 需要的最低版本
- 「用默认浏览器打开面板」按钮
- 「下载 Firefox」按钮
- 面板地址（方便手动粘贴）

这里有个细节：同设备的任何浏览器访问 `http://localhost:<端口>` 都是通的，
cookie 归那个浏览器自己管，绕开了老 WebView 的缺陷。但要注意
Via 这类套壳浏览器同样用系统 WebView，装了也白装；要的是自带内核的
（Firefox、Chrome）。

安卓 10+ 的设备实测正常，无此问题。

---

## 八、解压进度

首次启动要解压 824MB 的 rootfs，中低端机上 1~3 分钟。

进度按**压缩流已读字节数 / 资源总长度**算百分比（gzip 是流式的，读了多少
基本等于解了多少），界面上显示成：

```
首次启动：安装系统镜像
[▓▓▓▓▓▓▓▓▓▓▓▓▓░░░░]
解压系统镜像 87%（13808 个文件）
```

拿不到资源长度时退回按文件数显示（不定进度）。

---

## 九、可选模块

ASR 和语义检索体积太大，不塞进基线包，改成按需安装：

| 模块 | 内容 | 体积 |
| --- | --- | --- |
| 语义检索 | `sentence-transformers` | ~500MB |
| ASR | `funasr` + `torch` + `torchaudio` | ~1.5GB |

在应用启动页点「可选模块」触发。装的时候是在 proot 里跑
`python3 -m pip install`，用的是 rootfs 自己的 pip 和 glibc，
所以**同样不需要编译**——`torch 2.15.0` 有 `manylinux_2_28_aarch64` wheel，
Debian bookworm 的 glibc 2.36 够用。

---

## 十、DNS

rootfs 是在 CI / WSL 里构建的，里面 `/etc/resolv.conf` 只能写构建期地址
（WSL 下是 `10.255.255.254` 这种虚拟网关），拿到手机上完全不解析，
表现就是面板报：

```
Cannot connect to host api.bilibili.com:443 ssl:default
[Temporary failure in name resolution]
```

两层处理：

1. **构建时**只写公共 DNS，不拷贝构建机的（`build-rootfs.sh`）
2. **每次启动**由 `DnsSync.kt` 把 rootfs 的 `resolv.conf` 重写成阿里云 DNS：

```
# generated by BiliLearn
nameserver 223.5.5.5
nameserver 223.6.6.6
options timeout:2 attempts:3
```

写死而不是读系统 DNS，是因为安卓的 DNS 列表里常有
`fe80::xxxx%wlan0` 这种带作用域后缀的 IPv6 链路地址，直接写进
glibc 的 `resolv.conf` 反而会解析失败。写死公共 DNS 换网络也不用重探。

---

## 十一、已知限制

- 首次启动解压 300MB，中低端机 1~3 分钟。
- proot 走 ptrace，syscall 有 5~20% 开销。这是网络 IO 型应用，基本无感。
- 只做了 `arm64-v8a` 和 `x86_64`。
- 老 WebView（< Chrome 80）只能走外部浏览器，体验不完整。
- rootfs 固定 Debian bookworm + Python 3.11，和项目 CI 用的 3.10/3.12 略有差异，
  实测运行正常。

---

## 十二、踩过的坑

记下来免得以后重踩。

1. **GNU tar 长文件名**：超过 100 字节的路径会用 `L` 类型条目。
   最初的解析器先把 `gnuLongName` 置空再用它，导致所有长路径被截断
   （`pydantic_core....so` 变成 `...gnu.`），Python 报
   `cannot import name 'ArgsKwargs'`。
2. **目录/文件同名冲突**：tar 里偶尔先落文件后落同名目录，解压时要先清掉阻碍。
3. **`Process.isAlive()`**：Java 8 API，安卓 7 的 runtime 没有，用
   `exitValue()` 抛 `IllegalThreadStateException` 判断。
4. **`java.nio.file`**：API 26+ 才有，minSdk 24 不能用。软链接改用 toybox 的
   `/system/bin/ln`（安卓 6 起就有）批量建。
5. **zip 打包 OOM**：824MB 的 rootfs 用 `zip` 会吃 6GB 内存被 kill。
   改成 `tar | gzip -1` 流式压缩，内存恒定。
6. **assets 二次解压**：`aapt` 看到 `.tar.gz` 会当成 tar 处理并解压进 APK。
   扩展名改成 `.bin` 并在 `noCompress` 里声明，才会原样存储。
7. **StateFlow 覆盖**：`@Volatile var state = MutableStateFlow(...)` 在 Service
   创建时被替换，Activity 早先订阅的旧对象收不到更新。改成 companion 里的单例。
8. **`setAcceptCookie` 调晚了**：在 WebView 构造之后设置不生效，
   `Set-Cookie` 直接被丢。要在创建 WebView **之前**打开。
9. **cookie 不落盘**：默认只在内存，`force-stop` 就丢。在 `onPageFinished`
   里 `CookieManager.flush()`。
10. **签名配置顺序**：`signingConfigs` 必须在 `buildTypes` 之前声明，
    否则 `findByName` 拿到 null，产物变成 `*-unsigned.apk`。
