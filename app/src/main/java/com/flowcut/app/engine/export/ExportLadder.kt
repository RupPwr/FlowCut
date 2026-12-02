package com.flowcut.app.engine.export

object ExportLadder {
    /**
     * Generates an ordered list of encoder codec candidates that strictly preserve the
     * user-selected resolution and FPS. Resolution and FPS are NEVER silently downgraded.
     */
    fun candidates(req: OutputSpec): List<OutputSpec> {
        val out = LinkedHashSet<OutputSpec>()
        val other = if (req.codec == OutCodec.AVC) OutCodec.HEVC else OutCodec.AVC
        out += req
        out += req.copy(codec = other)
        return out.toList()
    }
}
