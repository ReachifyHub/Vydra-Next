package boostlyte.vydra.engine

/**
 * Natural alphanumeric comparator so filenames like "01.jpg", "2.jpg", "scene_01.mp4",
 * "scene_2.mp4", and "scene_10.mp4" sort in human numeric order rather than ASCII order.
 */
object NaturalSort : Comparator<String> {
    override fun compare(a: String?, b: String?): Int {
        if (a === b) return 0
        if (a == null) return -1
        if (b == null) return 1

        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length

        while (ia < la && ib < lb) {
            val ca = a[ia]
            val cb = b[ib]

            if (ca.isDigit() && cb.isDigit()) {
                val startA = ia
                val startB = ib
                while (ia < la && a[ia].isDigit()) ia++
                while (ib < lb && b[ib].isDigit()) ib++

                var nzA = startA
                while (nzA < ia && a[nzA] == '0') nzA++
                var nzB = startB
                while (nzB < ib && b[nzB] == '0') nzB++

                val sigLenA = ia - nzA
                val sigLenB = ib - nzB
                if (sigLenA != sigLenB) return sigLenA.compareTo(sigLenB)

                for (k in 0 until sigLenA) {
                    val da = a[nzA + k]
                    val db = b[nzB + k]
                    if (da != db) return da.compareTo(db)
                }

                // Equal numeric value (e.g. "01" vs "1"): fewer leading zeros comes first, or shorter token
                val rawLenA = ia - startA
                val rawLenB = ib - startB
                if (rawLenA != rawLenB) return rawLenA.compareTo(rawLenB)
            } else {
                val lowerA = ca.lowercaseChar()
                val lowerB = cb.lowercaseChar()
                if (lowerA != lowerB) return lowerA.compareTo(lowerB)
                ia++
                ib++
            }
        }

        val lenCmp = (la - ia).compareTo(lb - ib)
        if (lenCmp != 0) return lenCmp
        return a.compareTo(b)
    }
}
