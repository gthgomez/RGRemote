package com.rgremote.app.google

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class MalformedProtoWireException(message: String) : IOException(message)

object ProtoWire {
    private const val MAX_FRAME_SIZE_BYTES = 65_536 // 64KB limit

    data class Field(
        val number: Int,
        val wireType: Int,
        val varint: Long? = null,
        val bytes: ByteArray? = null
    )

    fun frame(message: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            writeVarint(message.size.toLong())
            write(message)
        }.toByteArray()

    fun readFrame(input: InputStream): ByteArray =
        readFrame(input) { failure -> MalformedProtoWireException("Incomplete protobuf frame").apply { initCause(failure) } }

    internal fun readFrame(input: InputStream, partialFrame: (IOException) -> IOException): ByteArray {
        val first = input.read()
        if (first < 0) throw EOFException("Connection closed before reading protobuf frame")
        try {
            return readFrameBody(input, first)
        } catch (error: MalformedProtoWireException) {
            throw error
        } catch (error: IOException) {
            throw partialFrame(error)
        }
    }

    private fun readFrameBody(input: InputStream, first: Int): ByteArray {
        val size = readVarint(input, first)
        if (size !in 1L..MAX_FRAME_SIZE_BYTES.toLong()) {
            throw MalformedProtoWireException("Invalid protobuf frame size: $size bytes")
        }
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) throw EOFException("Connection closed while reading protobuf frame")
            offset += read
        }
        return bytes
    }

    fun parse(bytes: ByteArray): List<Field> {
        val fields = mutableListOf<Field>()
        var index = 0
        while (index < bytes.size) {
            val key = readVarint(bytes, index)
            index = key.nextIndex
            val field = key.value ushr 3
            if (field !in 1L..0x1fff_ffffL) {
                throw MalformedProtoWireException("Invalid protobuf field number: $field")
            }
            val fieldNumber = field.toInt()
            val wireType = (key.value and 0x07).toInt()
            when (wireType) {
                0 -> {
                    val value = readVarint(bytes, index)
                    index = value.nextIndex
                    fields += Field(fieldNumber, wireType, varint = value.value)
                }
                2 -> {
                    val length = readVarint(bytes, index)
                    index = length.nextIndex
                    val lengthValue = length.value
                    if (lengthValue < 0 || lengthValue > Int.MAX_VALUE) {
                        throw MalformedProtoWireException("Invalid length-delimited field length: $lengthValue")
                    }
                    val end = index + lengthValue.toInt()
                    if (end > bytes.size || end < index) {
                        throw MalformedProtoWireException("Length-delimited field overran frame")
                    }
                    fields += Field(fieldNumber, wireType, bytes = bytes.copyOfRange(index, end))
                    index = end
                }
                else -> throw MalformedProtoWireException("Unsupported protobuf wire type $wireType")
            }
        }
        return fields
    }

    fun message(vararg fields: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            fields.forEach { write(it) }
        }.toByteArray()

    fun varintField(number: Int, value: Long): ByteArray =
        ByteArrayOutputStream().apply {
            writeVarint(((number shl 3) or 0).toLong())
            writeVarint(value)
        }.toByteArray()

    fun stringField(number: Int, value: String): ByteArray =
        bytesField(number, value.toByteArray(Charsets.UTF_8))

    fun bytesField(number: Int, bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            writeVarint(((number shl 3) or 2).toLong())
            writeVarint(bytes.size.toLong())
            write(bytes)
        }.toByteArray()

    fun messageField(number: Int, message: ByteArray): ByteArray =
        bytesField(number, message)

    fun OutputStream.writeFrame(message: ByteArray) {
        write(frame(message))
        flush()
    }

    private data class VarintRead(val value: Long, val nextIndex: Int)

    private fun ByteArrayOutputStream.writeVarint(value: Long) {
        var current = value
        while (true) {
            if ((current and 0x7FL.inv()) == 0L) {
                write(current.toInt())
                return
            }
            write(((current and 0x7F) or 0x80).toInt())
            current = current ushr 7
        }
    }

    private fun readVarint(input: InputStream, first: Int): Long {
        var shift = 0
        var result = 0L
        while (shift < 64) {
            val byte = if (shift == 0) first else input.read()
            if (byte < 0) throw EOFException("Connection closed while reading varint")
            if (shift == 63 && byte > 1) throw MalformedProtoWireException("Protobuf varint overflow")
            result = result or ((byte.toLong() and 0x7F) shl shift)
            if ((byte and 0x80) == 0) return result
            shift += 7
        }
        throw MalformedProtoWireException("Malformed protobuf varint")
    }

    private fun readVarint(bytes: ByteArray, startIndex: Int): VarintRead {
        var shift = 0
        var result = 0L
        var index = startIndex
        while (shift < 64 && index < bytes.size) {
            val byte = bytes[index].toInt() and 0xFF
            if (shift == 63 && byte > 1) throw MalformedProtoWireException("Protobuf varint overflow")
            result = result or ((byte.toLong() and 0x7F) shl shift)
            index += 1
            if ((byte and 0x80) == 0) return VarintRead(result, index)
            shift += 7
        }
        throw MalformedProtoWireException("Malformed protobuf varint")
    }
}
