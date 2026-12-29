package com.kylian.dictation.local

/**
 * The language model that writes AI Compose requests on this phone: Google's Gemma 4 E2B in the
 * format of the LiteRT-LM runtime, under the Apache 2.0 license.
 *
 * It was the smallest model we tried that writes what was asked without inventing details. The link
 * names a fixed revision, because the files in that repository are replaced now and then.
 */
object WriterModel : DownloadableModel {
    const val DISPLAY_NAME = "Gemma 4 E2B"

    override val id = "gemma-4-e2b"
    override val fileName = "gemma-4-E2B-it.litertlm"
    override val sizeBytes = 2_481_831_936L
    override val sha256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
    override val downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/" +
        "c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm"

    /** The runtime keeps a copy of the weights in the layout this processor wants, to load faster. */
    override val installedBytes = sizeBytes + 800_000_000L
}
