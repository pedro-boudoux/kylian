package com.kylian.dictation.local

/**
 * Quantized Parakeet GGML models that run locally on the phone. Both cover 25 European languages
 * with automatic language detection and are integrity-checked with SHA-256 on download.
 */
enum class ParakeetModel(
    val id: String,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
) {
    ULTRA(
        id = "parakeet-ultra-q4_k",
        displayName = "Parakeet Ultra",
        fileName = "ggml-parakeet-ultra-q4_k.bin",
        sizeBytes = 415_611_879L,
        sha256 = "c463493169bd63c4de3787357f1c41f1cd51f83fb0b05a56bf64990fcc82f2f6",
        downloadUrl = "https://huggingface.co/AshBuk/dabri-models/resolve/main/ggml-parakeet-ultra-q4_k.bin",
    ),
    V3(
        id = "parakeet-v3-q4_k",
        displayName = "Parakeet v3",
        fileName = "ggml-parakeet-tdt-0.6b-v3-q4_k.bin",
        sizeBytes = 415_611_879L,
        sha256 = "8b205b8b39c6535e153de6fb11c51db46125d45c4f16ba496fe41a0fe71b885e",
        downloadUrl = "https://huggingface.co/ggml-org/parakeet-GGUF/resolve/main/ggml-parakeet-tdt-0.6b-v3-q4_k.bin",
    ),
    ;

    val sizeMb: Int get() = ((sizeBytes + 500_000L) / 1_000_000L).toInt()

    companion object {
        val DEFAULT = ULTRA

        fun byId(id: String?): ParakeetModel = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
