package com.go.rc

import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * 剪贴板测试里的“别的程序”：AWT 读自己写的内容时直接给内存里的那一份，不经过系统，只有换一个进程才试得出真的写成了什么。
 *
 * `read` 打印剪贴板里有什么；`image` 放一张只有位图、没有 PNG 的图，等标准输入关闭再退出（X11 上内容由放它的程序提供）。
 */
fun main(args: Array<String>) {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    when (args.first()) {
        "read" -> {
            if (clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) println("text=${clipboard.getData(DataFlavor.stringFlavor)}")
            if (clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) {
                val image = clipboard.getData(DataFlavor.imageFlavor) as Image
                println("image=${image.getWidth(null)}x${image.getHeight(null)}")
            }
            if (clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor)) {
                (clipboard.getData(DataFlavor.javaFileListFlavor) as List<*>).forEach { println("file=${(it as File).path}") }
            }
        }

        "image" -> {
            val image = BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB).apply { setRGB(11, 13, 0x3366CC) }
            clipboard.setContents(
                object : Transferable {
                    override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)

                    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor

                    override fun getTransferData(flavor: DataFlavor) = image
                },
                null,
            )
            println("ready")
            System.`in`.read()
        }
    }
    exitProcess(0) // AWT 的线程会让进程一直开着
}

/** 从测试里启动上面的程序。 */
internal object ClipboardProbe {
    private fun start(command: String): Process =
        ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Dstdout.encoding=UTF-8",
            "-cp",
            System.getProperty("java.class.path"),
            "com.go.rc.ClipboardProbeKt",
            command,
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

    fun read(): List<String> {
        val process = start("read")
        val lines = process.inputStream.bufferedReader().readLines()
        check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0) { "读剪贴板的进程没有正常结束" }
        return lines
    }

    /** 别的程序复制了一张 120×80 的位图，期间执行 [block]。 */
    fun <T> withCopiedBitmap(block: () -> T): T {
        val process = start("image")
        try {
            check(process.inputStream.bufferedReader().readLine() == "ready") { "写剪贴板的进程没有起来" }
            return block()
        } finally {
            process.outputStream.close()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }
}
