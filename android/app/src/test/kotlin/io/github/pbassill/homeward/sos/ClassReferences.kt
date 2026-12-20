package io.github.pbassill.homeward.sos

import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile

/** What one compiled class mentions, read from its constant pool. The compiler cannot leave anything out. */
class ClassReferences(val name: String, val mentions: Set<String>, val calls: Set<String>) {
    /** The top-level class or file, because the compiler puts parts of a function in classes of their own. */
    val owner: String get() = name.substringBefore('$')

    companion object {
        /** Every class of the app, whichever team wrote it. */
        fun ofApp(anyClass: Class<*>): List<ClassReferences> {
            val place = File(checkNotNull(anyClass.protectionDomain).codeSource.location.toURI())
            return classFiles(place).map(::read)
        }

        private fun classFiles(place: File): List<ByteArray> = if (place.isDirectory) {
            place.walk().filter { it.extension == "class" }.map { it.readBytes() }.toList()
        } else {
            ZipFile(place).use { zip ->
                zip.entries().asSequence().filter { it.name.endsWith(".class") }.map { zip.getInputStream(it).readBytes() }.toList()
            }
        }

        /** The constant pool as in the Java Virtual Machine Specification, section 4.4. */
        fun read(bytes: ByteArray): ClassReferences {
            val input = DataInputStream(bytes.inputStream())
            check(input.readInt() == 0xCAFEBABE.toInt()) { "not a class" }
            input.readInt()
            val texts = HashMap<Int, String>()
            val named = HashMap<Int, Int>()
            val classes = mutableListOf<Int>()
            val strings = mutableListOf<Int>()
            val members = mutableListOf<Pair<Int, Int>>()
            val count = input.readUnsignedShort()
            var index = 1
            while (index < count) {
                when (val tag = input.readUnsignedByte()) {
                    1 -> texts[index] = input.readUTF()
                    7 -> named[index] = input.readUnsignedShort().also { classes += index }
                    8 -> strings += input.readUnsignedShort()
                    9, 10, 11 -> members += input.readUnsignedShort() to input.readUnsignedShort()
                    12 -> named[index] = input.readUnsignedShort().also { input.readUnsignedShort() }
                    3, 4, 17, 18 -> input.readInt()
                    5, 6 -> {
                        input.readLong()
                        index++
                    }
                    15 -> input.skipBytes(3)
                    16, 19, 20 -> input.readUnsignedShort()
                    else -> error("unknown constant $tag")
                }
                index++
            }
            fun nameOf(of: Int) = texts.getValue(named.getValue(of)).replace('/', '.')
            input.readUnsignedShort()
            return ClassReferences(
                name = nameOf(input.readUnsignedShort()),
                mentions = (classes.map(::nameOf) + strings.map { texts.getValue(it) }).toSet(),
                calls = members.map { (type, member) -> nameOf(type) + "." + nameOf(member) }.toSet(),
            )
        }
    }
}
