package com.bililearn.proot

import java.io.File
import java.io.InputStream

/**
 * 极简 tar 解包器，只处理 rootfs 里实际会出现的条目类型。
 *
 * 为什么不用第三方库：只需要 ustar 格式（GNU tar 默认写的就是），
 * 普通文件 / 目录 / 软链接 / 硬链接四种类型就够。
 * 引入 commons-compress 会让 APK 多几百 KB，还要额外校验。
 */
object TarExtractor {

    private const val BLOCK = 512

    /**
     * @param input 已解压好的 tar 流（调用方负责 gzip 层）
     * @param target 目标目录
     * @param onProgress 每处理一个条目回调一次：(已解出的字节数, 条目数)
     */
    fun extract(
        input: InputStream,
        target: File,
        onProgress: (bytes: Long, entries: Int) -> Unit = { _, _ -> }
    ) {
        val header = ByteArray(BLOCK)
        var count = 0
        // 累计写入的字节数，用来算百分比（tar 总大小 ≈ 数据块总和）
        var written = 0L
        val pendingLinks = mutableListOf<Pair<File, String>>()
        // GNU tar 对超长路径会先写一条 'L' 条目，真正的路径在它的数据块里
        var gnuLongName: String? = null
        var gnuLongLink: String? = null

        while (true) {
            if (!readFully(input, header)) break
            if (header.all { it == 0.toByte() }) break

            val name = readString(header, 0, 100)
            val mode = readOctal(header, 100, 8)
            val size = readOctal(header, 124, 12)
            val type = header[156].toInt().toChar()

            // 'L' = GNU long name，'K' = GNU long link：数据块里是 NUL 结尾的字符串，
            // 后续一条才是真正的条目
            if (type == 'L' || type == 'K') {
                val buf = ByteArray(size)
                readFully(input, buf)
                skipBytes(input, padding(size))
                val s = String(buf, 0, buf.indexOf(0.toByte()).let { if (it < 0) buf.size else it },
                    Charsets.UTF_8)
                if (type == 'L') gnuLongName = s else gnuLongLink = s
                continue
            }

            // 先把 GNU 长名取出来再用，顺序不能反（之前的 bug 就是先清了变量）
            val longName = gnuLongName
            val linkName = gnuLongLink ?: readString(header, 157, 100)
            gnuLongName = null
            gnuLongLink = null

            // ustar 前缀（长文件名）
            var fullName = longName ?: name
            if (longName == null && readString(header, 257, 6).startsWith("ustar")) {
                val prefix = readString(header, 345, 155)
                if (prefix.isNotEmpty()) fullName = "$prefix/$name"
            }

            val safe = sanitize(fullName) ?: run {
                skipBytes(input, padded(size)); null
            } ?: continue

            val out = File(target, safe)
            if (!out.canonicalPath.startsWith(target.canonicalPath)) {
                skipBytes(input, padded(size))
                continue
            }

            when (type) {
                '5' -> { // 目录
                    if (out.exists() && !out.isDirectory) out.delete()
                    out.mkdirs()
                }
                '0', '\u0000', '7' -> { // 普通文件
                    // tar 里偶尔会出现「先建了同名目录、后面又是同名文件」的情况，
                    // 或者反过来（目录条目缺失，文件先落了地）。都要先清掉阻碍。
                    if (out.isDirectory) out.deleteRecursively()
                    out.parentFile?.mkdirs()
                    out.outputStream().use { fo -> copyN(input, fo, size) }
                    applyMode(out, mode)
                }
                '2' -> { // 软链接
                    if (out.isDirectory) out.deleteRecursively() else out.delete()
                    out.parentFile?.mkdirs()
                    pendingLinks.add(out to linkName)
                }
                '1' -> { // 硬链接
                    out.delete()
                    pendingLinks.add(out to linkName)
                }
                // '3' 字符设备 / '4' 块设备：proot 下由 -b /dev 覆盖，
                // 无 root 也建不出来，跳过
                else -> skipBytes(input, padded(size))
            }
            skipBytes(input, padding(size))
            written += padded(size)

            count++
            // 每个条目都回调，让上层能按字节算百分比
            if (count % 8 == 0 || size > 256 * 1024) onProgress(written, count)
        }

        // 链接延迟到所有实体创建完之后再建，避免目标还不存在。
        //
        // 为什么用 /system/bin/ln 而不是 Files.createSymbolicLink：
        // java.nio.file 需要 API 26，而 minSdk 是 24（安卓 7 真机是 API 25）。
        // toybox 的 ln 从 Android 6 起就存在，跨版本可靠。
        // 为了减少进程创建开销，把链接清单写进一个脚本，一次 shell 跑完。
        createSymlinks(pendingLinks, target)
        onProgress(written, count)
    }

    /**
     * 用 toybox 的 ln 批量建软链接。
     *
     * tar 里的链接目标有两种，都必须**原样保留**：
     *  - 绝对路径（/etc/ssl/certs）：这是相对 rootfs 根的路径。proot 运行时会把
     *    guest 的 "/" 映射到 rootfs，所以链接文字必须还是 "/etc/ssl/certs"。
     *    早期版本把它换算成了本机绝对路径（/data/user/0/<pkg>/files/rootfs/etc/...），
     *    结果 guest 里 openssl 找不到证书，报 CERTIFICATE_VERIFY_FAILED。
     *  - 相对路径（../lib/x.so）：内核按链接所在目录解析，原样保留。
     */
    private fun createSymlinks(links: List<Pair<File, String>>, rootfs: File) {
        if (links.isEmpty()) return
        val script = StringBuilder()
        script.append("set +e\n")
        links.forEach { (link, tgt) ->
            val p = link.absolutePath.replace("'", "'\\''")
            val t = tgt.replace("'", "'\\''")
            script.append("mkdir -p '").append(link.parentFile?.absolutePath?.replace("'", "'\\''"))
                .append("'\n")
            script.append("rm -f '").append(p).append("'\n")
            script.append("ln -sf '").append(t).append("' '").append(p).append("'\n")
        }
        val f = File(rootfs.parentFile, ".links.sh")
        f.writeText(script.toString())
        runCatching {
            ProcessBuilder("/system/bin/sh", f.absolutePath)
                .redirectErrorStream(true)
                .start()
                .inputStream.bufferedReader().readText()
                .let { if (it.isNotBlank()) android.util.Log.w("TarExtractor", "ln: $it") }
        }
        f.delete()
    }

    private fun sanitize(name: String): String? {
        var n = name.trimStart('.', '/')
        if (n.isEmpty()) return null
        if (n.contains("..")) return null
        return n
    }

    private fun applyMode(f: File, mode: Int) {
        val executable = mode and 0b001_000_000 != 0 || mode and 0b000_001_000 != 0 ||
                mode and 0b000_000_001 != 0
        if (executable) f.setExecutable(true, false)
        if (mode and 0b100_000_000 != 0) f.setReadable(true, false)
        if (mode and 0b010_000_000 != 0) f.setWritable(true, false)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return off > 0
            off += n
        }
        return true
    }

    private fun readString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val max = minOf(off + len, buf.size)
        while (end < max && buf[end] != 0.toByte()) end++
        return String(buf, off, end - off, Charsets.UTF_8)
    }

    private fun readOctal(buf: ByteArray, off: Int, len: Int): Int {
        var v = 0
        for (i in off until minOf(off + len, buf.size)) {
            val c = buf[i].toInt() and 0xFF
            if (c == 0 || c == ' '.code) continue
            if (c < '0'.code || c > '7'.code) continue
            v = (v shl 3) + (c - '0'.code)
        }
        return v
    }

    private fun padding(size: Int) = (BLOCK - size % BLOCK) % BLOCK
    private fun padded(size: Int) = size + padding(size)

    private fun skipBytes(input: InputStream, n: Int) {
        var left = n.toLong()
        val buf = ByteArray(8192)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (r < 0) break
            left -= r
        }
    }

    private fun copyN(input: InputStream, out: java.io.OutputStream, n: Int) {
        var left = n
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(left, buf.size))
            if (r < 0) break
            out.write(buf, 0, r)
            left -= r
        }
    }
}
