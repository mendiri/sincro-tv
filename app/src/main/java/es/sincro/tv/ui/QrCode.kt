package es.sincro.tv.ui

import android.graphics.Bitmap

/**
 * Generador ligero y autónomo de códigos QR (ISO/IEC 18004, nivel de corrección L, modo Byte, versiones 1..6).
 * Sin dependencias externas: sirve para mostrar en la tele la URL de ajustes/mando y abrirla al instante desde el móvil.
 */
object QrCode {
    data class Matrix(val size: Int, val modules: BooleanArray) {
        operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    // Tabla para EC Level L, versiones 1..6: (totalDataCodewords, ecCodewordsPerBlock, alignmentCenters)
    private data class VerSpec(val ver: Int, val dataBytes: Int, val ecBytes: Int, val align: IntArray)

    private val SPECS = listOf(
        VerSpec(1, 19, 7, intArrayOf()),
        VerSpec(2, 34, 10, intArrayOf(6, 18)),
        VerSpec(3, 55, 15, intArrayOf(6, 22)),
        VerSpec(4, 80, 20, intArrayOf(6, 26)),
        VerSpec(5, 108, 26, intArrayOf(6, 30)),
        VerSpec(6, 136, 18, intArrayOf(6, 34)), // v6-L usa 2 bloques de 68 datos + 18 EC cada uno
    )

    fun encode(text: String): Matrix {
        val data = text.toByteArray(Charsets.UTF_8)
        val spec = SPECS.firstOrNull { data.size + 2 <= it.dataBytes }
            ?: throw IllegalArgumentException("Texto demasiado largo para QR (${data.size} bytes)")

        // 1. Flujo de bits en modo Byte (0100) + longitud (8 bits) + datos + terminador + padding
        val bits = ArrayList<Int>(spec.dataBytes * 8)
        fun push(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits += (value ushr i) and 1
        }
        push(0b0100, 4)
        push(data.size, 8)
        for (b in data) push(b.toInt() and 0xFF, 8)
        val capacityBits = spec.dataBytes * 8
        push(0, minOf(4, capacityBits - bits.size))
        while (bits.size % 8 != 0) bits += 0
        val pad = intArrayOf(0xEC, 0x11)
        var pi = 0
        while (bits.size < capacityBits) {
            push(pad[pi and 1], 8)
            pi++
        }

        val dataCw = IntArray(spec.dataBytes) { i ->
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            v
        }

        // 2. Bloques Reed-Solomon (v1..v5 tienen 1 bloque; v6-L tiene 2 bloques iguales de 68 bytes)
        val blocks = if (spec.ver == 6) 2 else 1
        val blkLen = spec.dataBytes / blocks
        val dataBlocks = Array(blocks) { b -> dataCw.copyOfRange(b * blkLen, (b + 1) * blkLen) }
        val ecBlocks = Array(blocks) { b -> rsCompute(dataBlocks[b], spec.ecBytes) }

        val codewords = ArrayList<Int>(spec.dataBytes + blocks * spec.ecBytes)
        for (i in 0 until blkLen) for (b in 0 until blocks) codewords += dataBlocks[b][i]
        for (i in 0 until spec.ecBytes) for (b in 0 until blocks) codewords += ecBlocks[b][i]

        // 3. Montar matriz
        val size = 17 + spec.ver * 4
        val mod = BooleanArray(size * size)
        val isFunc = BooleanArray(size * size)

        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                mod[y * size + x] = dark
                isFunc[y * size + x] = true
            }
        }

        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                val x = cx + dx; val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    setFunc(x, y, dist != 2 && dist != 4)
                }
            }
        }

        drawFinder(3, 3)
        drawFinder(size - 4, 3)
        drawFinder(3, size - 4)

        // Timing patterns
        for (i in 0 until size) {
            if (!isFunc[6 * size + i]) setFunc(i, 6, i % 2 == 0)
            if (!isFunc[i * size + 6]) setFunc(6, i, i % 2 == 0)
        }

        // Alignment patterns
        for (ay in spec.align) for (ax in spec.align) {
            if ((ax == 6 && ay == 6) || (ax == 6 && ay == size - 7) || (ax == size - 7 && ay == 6)) continue
            for (dy in -2..2) for (dx in -2..2) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunc(ax + dx, ay + dy, dist != 1)
            }
        }

        // Reservar zonas de formato (15 bits alrededor de finders) + dark module
        for (i in 0..8) {
            if (i != 6) {
                setFunc(8, i, false)
                setFunc(i, 8, false)
            }
        }
        for (i in 0 until 8) {
            setFunc(size - 1 - i, 8, false)
            setFunc(8, size - 1 - i, false)
        }
        setFunc(8, size - 8, true)

        // 4. Colocar bits en zigzag con máscara 0 ((x + y) % 2 == 0)
        val mask = 0
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var x = size - 1
        var upward = true
        while (x >= 1) {
            if (x == 6) x--
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (col in 0..1) {
                    val xx = x - col
                    if (!isFunc[y * size + xx]) {
                        val bit = if (bitIdx < totalBits) ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) == 1 else false
                        val masked = if (((xx + y) and 1) == 0) !bit else bit
                        mod[y * size + xx] = masked
                        bitIdx++
                    }
                }
            }
            upward = !upward
            x -= 2
        }

        // 5. Escribir formato (EC L = 01, mask = 000 -> data5 = 0b01000)
        val fmtBits = formatBits(0b01, mask)
        for (i in 0..5) mod[i * size + 8] = ((fmtBits ushr i) and 1) == 1
        mod[7 * size + 8] = ((fmtBits ushr 6) and 1) == 1
        mod[8 * size + 8] = ((fmtBits ushr 7) and 1) == 1
        mod[8 * size + 7] = ((fmtBits ushr 8) and 1) == 1
        for (i in 9..14) mod[8 * size + (14 - i)] = ((fmtBits ushr i) and 1) == 1

        for (i in 0..7) mod[8 * size + (size - 1 - i)] = ((fmtBits ushr i) and 1) == 1
        for (i in 8..14) mod[(size - 15 + i) * size + 8] = ((fmtBits ushr i) and 1) == 1

        return Matrix(size, mod)
    }

    fun toBitmap(text: String, pixelSize: Int = 360, fg: Int = Ui.FG, bg: Int = 0xFFFFFFFF.toInt()): Bitmap {
        val m = encode(text)
        val quiet = 3
        val total = m.size + quiet * 2
        val scale = (pixelSize / total).coerceAtLeast(2)
        val dim = total * scale
        val pixels = IntArray(dim * dim) { bg }
        for (y in 0 until m.size) {
            for (x in 0 until m.size) {
                if (!m[x, y]) continue
                val x0 = (x + quiet) * scale
                val y0 = (y + quiet) * scale
                for (dy in 0 until scale) {
                    val row = (y0 + dy) * dim + x0
                    for (dx in 0 until scale) pixels[row + dx] = fg
                }
            }
        }
        return Bitmap.createBitmap(pixels, dim, dim, Bitmap.Config.ARGB_8888)
    }

    private fun formatBits(ecBits: Int, mask: Int): Int {
        val data = (ecBits shl 3) or mask
        var rem = data
        for (i in 0 until 10) rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a; var y = b; var r = 0
        for (i in 0 until 8) {
            if ((y and 1) != 0) r = r xor x
            val hi = (x and 0x80) != 0
            x = (x shl 1) and 0xFF
            if (hi) x = x xor 0x1D
            y = y ushr 1
        }
        return r
    }

    private fun rsCompute(data: IntArray, ecCount: Int): IntArray {
        // Polinomio generador de grado ecCount en GF(256)
        var gen = intArrayOf(1)
        var root = 1
        for (i in 0 until ecCount) {
            val next = IntArray(gen.size + 1)
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor gfMul(gen[j], root)
            }
            gen = next
            root = gfMul(root, 2)
        }
        val rem = IntArray(ecCount)
        for (d in data) {
            val factor = d xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecCount - 1)
            rem[ecCount - 1] = 0
            for (j in 0 until ecCount) {
                rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return rem
    }
}
