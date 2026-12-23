package app.castify.domain.inspection

/**
 * Video segments disguised as images: some sites serve each HLS segment as a picture
 * (JPEG, PNG…) with the real MPEG-TS video glued after it. Their own player cuts the
 * picture off; a standard player fails with "not a Transport Stream".
 *
 * The video start is found by its signature, not by a site-specific formula: MPEG-TS is
 * a run of 188-byte packets that each start with the sync byte `0x47`.
 */
object DisguisedSegment {

    /** Bytes needed to tell whether a segment starts with a picture. */
    const val HEAD_BYTES = 12

    private const val SYNC: Byte = 0x47
    private const val PACKET = 188
    /** Consecutive packets required: a picture can't fake this by chance. */
    private const val PACKETS = 5

    /** Bytes to scan again when more data arrives (a run may straddle two chunks). */
    const val SCAN_OVERLAP = PACKET * PACKETS

    /** True when [head] (the first bytes of a segment) is the start of a picture. */
    fun startsWithImage(head: ByteArray, length: Int = head.size): Boolean {
        fun at(i: Int, vararg bytes: Int) = length >= i + bytes.size &&
            bytes.indices.all { head[i + it] == bytes[it].toByte() }
        return at(0, 0xFF, 0xD8, 0xFF) || // JPEG
            at(0, 0x89, 0x50, 0x4E, 0x47) || // PNG
            at(0, 0x47, 0x49, 0x46, 0x38, 0x39, 0x61) || at(0, 0x47, 0x49, 0x46, 0x38, 0x37, 0x61) || // GIF89a / GIF87a
            (at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50)) || // RIFF….WEBP
            at(0, 0x42, 0x4D) // BMP
    }

    /**
     * A decoy: the whole segment ([complete] = the data ended within what was read) is a
     * picture with no video after it. Some servers answer that instead of the video, even to
     * the site's own player: the stream can't be played.
     */
    fun isDecoy(data: ByteArray, complete: Boolean): Boolean =
        complete && startsWithImage(data) && tsStart(data) == null

    /**
     * Offset of the first of [PACKETS] consecutive MPEG-TS packets in [data] (its first
     * [length] bytes), searched from [from] (never offset 0, the picture header); null when
     * not (yet) found. Data read in chunks: pass the previous end minus [SCAN_OVERLAP].
     */
    fun tsStart(data: ByteArray, length: Int = data.size, from: Int = 1): Int? {
        val last = length - PACKET * (PACKETS - 1) - 1
        for (i in maxOf(1, from)..last) {
            if ((0 until PACKETS).all { data[i + it * PACKET] == SYNC }) return i
        }
        return null
    }
}
