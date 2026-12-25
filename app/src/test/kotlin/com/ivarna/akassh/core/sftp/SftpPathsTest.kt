package com.ivarna.akassh.core.sftp

import org.junit.Assert.assertEquals
import org.junit.Test

class SftpPathsTest {

    @Test
    fun `normalize cleans up absolute paths`() {
        val cases = mapOf(
            "/" to "/",
            "//" to "/",
            "/home/" to "/home",
            "/home//akane///x" to "/home/akane/x",
            "/home/./akane/." to "/home/akane",
            "/home/akane/../root" to "/home/root",
            "/.." to "/",
            "/../../etc" to "/etc",
            "/a/b/../../.." to "/",
        )
        for ((path, expected) in cases) assertEquals(path, expected, SftpPaths.normalize(path))
    }

    @Test
    fun `normalize keeps relative paths relative`() {
        val cases = mapOf(
            "" to ".",
            "." to ".",
            "./" to ".",
            "a/" to "a",
            "a/.." to ".",
            ".." to "..",
            "../../a" to "../../a",
            "a/../../b" to "../b",
        )
        for ((path, expected) in cases) assertEquals(path, expected, SftpPaths.normalize(path))
    }

    @Test
    fun `names are left as they are`() {
        for (path in listOf("/a b/ c ", "/...", "/..a/b..", "/.ssh", "/a\\b/*?", "/ü/日本", "/ ")) {
            assertEquals(path, SftpPaths.normalize(path))
        }
    }

    @Test
    fun `join stays below the directory`() {
        assertEquals("/a", SftpPaths.join("/", "a"))
        assertEquals("/a/b", SftpPaths.join("/a", "b"))
        assertEquals("/a/b", SftpPaths.join("/a/", "b/"))
        assertEquals("/a/b", SftpPaths.join("/a", "/b"))
        assertEquals("/my files/new file", SftpPaths.join("/my files", "new file"))
        assertEquals("/a", SftpPaths.join("/a", ""))
        assertEquals("/", SftpPaths.join("/a", ".."))
        assertEquals("b", SftpPaths.join("", "b"))
        assertEquals("b", SftpPaths.join("", "/b"))
        assertEquals("a/b", SftpPaths.join("a", "b"))
    }

    @Test
    fun `parent stops at the root`() {
        assertEquals("/a", SftpPaths.parent("/a/b"))
        assertEquals("/a", SftpPaths.parent("/a/b/"))
        assertEquals("/", SftpPaths.parent("/a"))
        assertEquals("/", SftpPaths.parent("/"))
        assertEquals("/my files", SftpPaths.parent("/my files/x y"))
        assertEquals(".", SftpPaths.parent("a"))
        assertEquals("..", SftpPaths.parent("."))
        assertEquals("..", SftpPaths.parent(""))
        assertEquals("../..", SftpPaths.parent(".."))
    }

    @Test
    fun `breadcrumbs lead from the root to the path`() {
        assertEquals(listOf(SftpBreadcrumb("/", "/")), SftpPaths.breadcrumbs("/"))
        assertEquals(
            listOf(
                SftpBreadcrumb("/", "/"),
                SftpBreadcrumb("home", "/home"),
                SftpBreadcrumb("my files", "/home/my files"),
            ),
            SftpPaths.breadcrumbs("/home//x/../my files/"),
        )
        assertEquals(
            listOf(SftpBreadcrumb("a", "a"), SftpBreadcrumb("b", "a/b")),
            SftpPaths.breadcrumbs("a/b"),
        )
        assertEquals(listOf(SftpBreadcrumb(".", ".")), SftpPaths.breadcrumbs(""))
    }
}
