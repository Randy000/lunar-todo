package com.randy.todo.core

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

interface Disk {
    fun read(name: String): String?
    fun write(name: String, text: String)
    fun delete(name: String)
}

/** 先写 .tmp 落盘再改名：断电 / 被杀，文件要么是旧的要么是新的，不会是半截 */
class FileDisk(private val dir: File) : Disk {
    init { dir.mkdirs() }

    override fun read(name: String): String? = File(dir, name).takeIf { it.exists() }?.readText()

    override fun write(name: String, text: String) {
        val tmp = File(dir, "$name.tmp")
        FileOutputStream(tmp).use { it.write(text.toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun delete(name: String) { File(dir, name).delete() }
}
