package com.go.rc.core.protocol.file

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileProtocolTest {
    /** 线上格式发布后不能改（docs/03 §9.5）。 */
    @Test
    fun messageNamesAreFixed() {
        val messages =
            mapOf(
                FileMessage.Places(2) to """{"type":"places","id":2}""",
                FileMessage.PlaceList(2, listOf(FilePlace("disk", "C:", "C:\\", 5))) to
                    """{"type":"place-list","id":2,"places":[{"kind":"disk","name":"C:","path":"C:\\","free":5}]}""",
                FileMessage.ListFolder(2, "/a") to """{"type":"list","id":2,"path":"/a"}""",
                FileMessage.ListFolder(2, "/a", "b") to """{"type":"list","id":2,"path":"/a","name":"b"}""",
                FileMessage.Listing(
                    2,
                    "/a",
                    "/",
                    listOf(FileInfo("b", folder = true, hidden = true), FileInfo("c", size = 3, modified = 9)),
                    more = true,
                ) to
                    """{"type":"listing","id":2,"path":"/a","parent":"/","entries":[{"name":"b","folder":true,"hidden":true},""" +
                    """{"name":"c","folder":false,"size":3,"modified":9,"hidden":false}],"more":true,"truncated":false,"photos":false,"readOnly":false}""",
                FileMessage.More(2) to """{"type":"more","id":2}""",
                FileMessage.CreateFolder(2, "/a", "b") to """{"type":"mkdir","id":2,"path":"/a","name":"b"}""",
                FileMessage.Created(2, "b") to """{"type":"created","id":2,"name":"b"}""",
                FileMessage.Delete(2, "/a", listOf("b")) to """{"type":"delete","id":2,"path":"/a","names":["b"]}""",
                FileMessage.Deleted(2) to """{"type":"deleted","id":2}""",
                FileMessage.Failed(2, "no-access") to """{"type":"failed","id":2,"reason":"no-access"}""",
                FileMessage.Fetch(2, "/a", listOf("b")) to """{"type":"fetch","id":2,"path":"/a","names":["b"]}""",
                FileMessage.Fetch(2, "", emptyList(), clipboard = 7) to """{"type":"fetch","id":2,"path":"","names":[],"clipboard":7}""",
                FileMessage.Offer(2, "b", 1, 3, 90, 40, "/x") to
                    """{"type":"offer","id":2,"name":"b","items":1,"files":3,"bytes":90,"manifest":40,"into":"/x","clipboard":false}""",
                FileMessage.Accept(2, 0) to """{"type":"accept","id":2,"offset":0}""",
                FileMessage.Ack(2, 5) to """{"type":"ack","id":2,"received":5}""",
                FileMessage.Done(2) to """{"type":"done","id":2}""",
                FileMessage.Pause(2, true) to """{"type":"pause","id":2,"paused":true}""",
                FileMessage.Cancel(2, "no-space") to """{"type":"cancel","id":2,"reason":"no-space"}""",
            )
        for ((message, text) in messages) {
            assertEquals(text, FileProtocol.encode(message))
            assertEquals(message, FileProtocol.decode(text))
        }
        assertNull(FileProtocol.decode("""{"type":"delete","id":1}"""), "不认识的类型整条忽略")
        assertNull(FileProtocol.decode("not json"))
        assertEquals(FileProblem.NO_SPACE, FileProblem.of("no-space"))
        assertEquals(FileProblem.CANCELED, FileProblem.of("以后才有的原因"), "不认识的原因也要停下来")
        assertEquals(PlaceKind.FOLDER, PlaceKind.of("以后才有的种类"))
    }

    @Test
    fun chunksCarryA64BitOffset() {
        val offset = 5_000_000_000L
        val bytes = FileProtocol.encodeChunk(3, offset, byteArrayOf(9, 1, 2, 3), start = 1, length = 3)
        assertContentEquals(byteArrayOf(3, 0, 0, 0, 0, 0xF2.toByte(), 0x05, 0x2A, 1, 0, 0, 0, 1, 2, 3), bytes)
        val chunk = FileProtocol.decodeChunk(bytes)!!
        assertEquals(3L to offset, chunk.id to chunk.offset)
        assertContentEquals(byteArrayOf(1, 2, 3), chunk.data)
        assertNull(FileProtocol.decodeChunk(bytes.copyOf(FileProtocol.HEADER_SIZE)), "没有数据")
        assertNull(FileProtocol.decodeChunk(ByteArray(4)))
        assertNull(FileProtocol.decodeChunk(ByteArray(FileProtocol.HEADER_SIZE + FileProtocol.MAX_CHUNK_DATA + 1)))
        assertNull(FileProtocol.decodeChunk(ByteArray(FileProtocol.HEADER_SIZE + 1) { -1 }), "位置为负")
    }

    @Test
    fun manifestsThatDoNotMatchTheOfferAreRejected() {
        fun check(
            vararg files: FileEntry,
            count: Int = files.size,
            extra: Long = 0,
        ): List<FileEntry>? {
            val manifest = FileProtocol.encodeManifest(files.toList())
            val bytes = manifest.size + files.sumOf { it.size } + extra
            return FileProtocol.decodeManifest(manifest, FileMessage.Offer(0, "a", 1, count, bytes, manifest.size))
        }
        val good = arrayOf(FileEntry("a", 7, modified = 5), FileEntry("b", 0), FileEntry("c", 0, folder = true))
        assertEquals(good.toList(), check(*good))
        assertNull(check(*good, count = 2), "数目对不上")
        assertNull(check(*good, extra = 1), "总长对不上")
        assertNull(check(FileEntry("a", -1)))
        assertNull(check(FileEntry("a", Long.MAX_VALUE), FileEntry("b", 1)), "总长溢出")
        assertNull(check(FileEntry(" ", 1)))
        assertNull(check(FileEntry("a", 1, folder = true)), "文件夹没有内容")
        assertNull(check(FileEntry("a/".repeat(40) + "b", 1)), "层数太多")
        assertNull(FileProtocol.decodeManifest("[".encodeToByteArray(), FileMessage.Offer(0, "a", 1, 1, 1, 1)))
    }

    @Test
    fun offersOutsideTheLimitsAreRejected() {
        val good = FileMessage.Offer(0, "a", items = 1, files = 2, bytes = 100, manifest = 60)
        assertTrue(FileProtocol.isAcceptable(good))
        val bad =
            listOf(
                good.copy(id = -1),
                good.copy(files = 0),
                good.copy(files = FileProtocol.MAX_FILES + 1),
                good.copy(items = 3),
                good.copy(manifest = 0),
                good.copy(manifest = FileProtocol.MAX_MANIFEST_BYTES + 1, bytes = Long.MAX_VALUE),
                good.copy(bytes = 59),
            )
        assertTrue(bad.none(FileProtocol::isAcceptable))
    }

    @Test
    fun pathsFromThePeerCannotEscapeOrMislead() {
        assertEquals(listOf("照片", "a.jpg"), SafePath.segments("照片/a.jpg"))
        assertEquals(listOf("file", "file", "etc", "passwd"), SafePath.segments("../../etc/passwd"))
        assertEquals(listOf("C_", "Windows", "x.dll"), SafePath.segments("C:\\Windows\\x.dll"))
        assertEquals(listOf("a"), SafePath.segments("/./a/"))
        assertEquals(listOf("file"), SafePath.segments("///"))
        assertEquals("合同gpj.exe", SafePath.name("合同\u202Egpj.exe"), "方向控制符会让它显示成 合同exe.jpg")
        assertEquals("a_b_", SafePath.name("a\u0000b?"))
        assertEquals("报告", SafePath.name("报告. . "), "Windows 会悄悄去掉结尾的点与空格")
        assertEquals(listOf("_NUL.txt", "_com1", "console.txt"), listOf("NUL.txt", "com1", "console.txt").map(SafePath::name))
        assertEquals("报告 (2).pdf", SafePath.numbered("报告.pdf", 2))
        assertEquals(".gitignore (1)", SafePath.numbered(".gitignore", 1))
    }

    @Test
    fun longNamesKeepTheirExtension() {
        val name = SafePath.name("很长的名字😀".repeat(40) + ".docx")
        assertTrue(name.endsWith(".docx") && name.encodeToByteArray().size <= SafePath.MAX_NAME_BYTES, name)
        assertEquals(name, name.encodeToByteArray().decodeToString(), "没有把一个字符切成两半")
    }
}
