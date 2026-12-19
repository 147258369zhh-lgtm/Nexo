package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.Model

data class LocalModelPreset(
    val id: String,
    val url: String,
    val fallbackUrls: List<String> = emptyList(),
    val expectedSizeBytes: Long?,
    val expectedSha256: String?,
    val license: String,
    val inputModalities: List<String>,
    val outputModalities: List<String>,
    val displayName: String = "",
) {
    val downloadUrls: List<String>
        get() = (listOf(url) + fallbackUrls).distinct()

    companion object {
        val Qwen3DynamicInt4 = LocalModelPreset(
            id = "qwen3-0.6b-litert-lm",
            url = "https://modelscope.cn/models/litert-community/Qwen3-0.6B/resolve/master/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
            ),
            expectedSizeBytes = 343_490_560L,
            expectedSha256 = "bf1aba9ce8d963124407353c6aa4cbf72eba78db21ae133de983eac672ce83e0",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )

        val Gemma3OneBInt4 = LocalModelPreset(
            id = "gemma3-1b-litert-lm",
            url = "https://modelscope.cn/models/litert-community/Gemma3-1B-IT/resolve/master/gemma3-1b-it-int4.litertlm",
            expectedSizeBytes = 584_417_280L,
            expectedSha256 = "1325ae366d31950f137c9c357b9fa89448b176d76998180c08ceaca78bba98be",
            license = "Gemma Terms of Use",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )

        val Gemma4E2B = LocalModelPreset(
            id = "gemma-4-e2b-litert-lm",
            // ModelScope mirrors the same artifact and is reachable from the default network in China.
            url = "https://modelscope.cn/models/litert-community/gemma-4-E2B-it-litert-lm/resolve/master/gemma-4-E2B-it.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            ),
            expectedSizeBytes = 2_588_147_712L,
            expectedSha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "Gemma 4 E2B",
        )

        val Gemma4E4B = LocalModelPreset(
            id = "gemma-4-e4b-litert-lm",
            url = "https://modelscope.cn/models/litert-community/gemma-4-E4B-it-litert-lm/resolve/master/gemma-4-E4B-it.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
            ),
            expectedSizeBytes = 3_659_530_240L,
            expectedSha256 = "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
            license = "Gemma Terms of Use",
            inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "Gemma 4 E4B",
        )

        val Gemma3nE2B = LocalModelPreset(
            id = "gemma-3n-e2b-litert-lm",
            url = "https://modelscope.cn/models/google/gemma-3n-E2B-it-litert-lm/resolve/master/gemma-3n-E2B-it-int4.litertlm",
            expectedSizeBytes = 3_655_827_456L,
            expectedSha256 = "2ed7bc3a0026c93d5b8a4544b352d9d00cd66ff0bac3ef6a20ac3d2cba4010d6",
            license = "Gemma Terms of Use",
            inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "Gemma 3n E2B",
        )

        val Kokoro82M = LocalModelPreset(
            id = "kokoro-82m-tts-litert-lm",
            url = "https://modelscope.cn/models/litert-community/Kokoro-82M/resolve/master/kokoro_int8_gpu_fp16.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/Kokoro-82M/resolve/main/kokoro_int8_gpu_fp16.litertlm",
            ),
            expectedSizeBytes = 294_750_530L,
            expectedSha256 = "1ef178b127ec48c737daf17eabb4cea5f6b3ffbc510aced270fe5c267bbeac52",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf("audio"),
            displayName = "Kokoro 82M",
        )

        val KokoroCpu = LocalModelPreset(
            id = "kokoro-82m-cpu-tts-litert-lm",
            url = "https://modelscope.cn/models/litert-community/Kokoro-82M/resolve/master/kokoro_int8_fp16.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/Kokoro-82M/resolve/main/kokoro_int8_fp16.litertlm",
            ),
            expectedSizeBytes = 294_783_298L,
            expectedSha256 = "e7b931ee5d4b7104012a838c9eee240d19ea69cb3ca269041a3274f83dbb7fa1",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf("audio"),
            displayName = "Kokoro 82M · CPU",
        )

        val PocketTts100M = LocalModelPreset(
            id = "pocket-tts-100m-litert-lm",
            url = "https://modelscope.cn/models/litert-community/pocket-tts/resolve/master/pocket_tts_int8.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/pocket-tts/resolve/main/pocket_tts_int8.litertlm",
            ),
            expectedSizeBytes = 760_061_960L,
            expectedSha256 = "9c5427cf3fe2d6680f8268e1c06537496be52d818ef12233a461bf193f314b3c",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf("audio"),
            displayName = "PocketTTS 100M",
        )

        val Phonon31M = LocalModelPreset(
            id = "phonon-31m-tts-litert-lm",
            url = "https://modelscope.cn/models/litert-community/phonon-31m-en/resolve/master/phonon_int8.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/phonon-31m-en/resolve/main/phonon_int8.litertlm",
            ),
            expectedSizeBytes = 87_205_888L,
            expectedSha256 = "b33a9a0d65acec36762db38a2bff6d899f4aab34b196bb56d89fab5665eabebe",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf("audio"),
            displayName = "Phonon 31M",
        )

        val ParakeetTdt06B = LocalModelPreset(
            id = "parakeet-tdt-0.6b-asr-litert-lm",
            url = "https://modelscope.cn/models/litert-community/parakeet-tdt-0.6b-v3/resolve/master/parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm",
            ),
            expectedSizeBytes = 614_588_752L,
            expectedSha256 = "66c5a74cf6c2c1d2b990901f6cece5bb53e3214dbceafa0989900a6f0eeb3504",
            license = "NVIDIA Open Model License",
            inputModalities = listOf("audio"),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "Parakeet TDT 0.6B",
        )

        val Qwen3Asr06B = LocalModelPreset(
            id = "qwen3-asr-0.6b-litert-lm",
            url = "https://modelscope.cn/models/litert-community/Qwen3-ASR-0.6B/resolve/master/qwen3_asr_0.6b_5s_i8.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/Qwen3-ASR-0.6B/resolve/main/qwen3_asr_0.6b_5s_i8.litertlm",
            ),
            expectedSizeBytes = 959_627_232L,
            expectedSha256 = "d4444d51f0c08142f57e16097673150f3ea02900a00b29a58a41f6e7578db251",
            license = "Apache-2.0",
            inputModalities = listOf("audio"),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "Qwen3 ASR 0.6B · 中文",
        )

        val MoonshineTiny = LocalModelPreset(
            id = "moonshine-tiny-asr-litert-lm",
            url = "https://modelscope.cn/models/litert-community/moonshine-tiny/resolve/master/moonshine_tiny_5s_i8.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/moonshine-tiny/resolve/main/moonshine_tiny_5s_i8.litertlm",
            ),
            expectedSizeBytes = 29_676_624L,
            expectedSha256 = "9876ebf427f9b46cf986d0e5f2cef9647249c54453082722b59f70411d15c4d1",
            license = "MIT",
            inputModalities = listOf("audio"),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "Moonshine Tiny · 英文",
        )

        val EmbeddingGemma2 = LocalModelPreset(
            id = "embeddinggemma-2-litert-lm",
            url = "https://modelscope.cn/models/litert-community/embeddinggemma-2-740m-litert-lm/resolve/master/embeddinggemma-2-740m.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/embeddinggemma-2-740m.litertlm",
            ),
            expectedSizeBytes = 484_622_336L,
            expectedSha256 = "e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c",
            license = "Gemma Terms of Use",
            inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
            outputModalities = listOf("embedding"),
            displayName = "EmbeddingGemma 2",
        )

        val Qwen3NpuSm8650 = LocalModelPreset(
            id = "qwen3-0.6b-sm8650-npu-litert-lm",
            url = "https://hf-mirror.com/macunaima/Qwen3-0.6B-SM8650-LiteRT-LM-AOT-Dynamic-INT8-Full/resolve/main/qwen3-0.6B-sm8650-aot-dynamic-int8.litertlm",
            fallbackUrls = listOf(
                "https://huggingface.co/macunaima/Qwen3-0.6B-SM8650-LiteRT-LM-AOT-Dynamic-INT8-Full/resolve/main/qwen3-0.6B-sm8650-aot-dynamic-int8.litertlm",
            ),
            expectedSizeBytes = 819_812_816L,
            expectedSha256 = "30aee1147ea6fc8bfed001a7dbb66e491c55a57b47c8faf87f6dd58f8c2cab3d",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "Qwen3 0.6B · NPU",
        )

        val Qwen25Small = LocalModelPreset(
            id = "qwen2.5-0.5b-instruct-gguf",
            url = "https://modelscope.cn/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/master/qwen2.5-0.5b-instruct-q4_k_m.gguf",
            fallbackUrls = listOf(
                "https://hf-mirror.com/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
            ),
            expectedSizeBytes = 491_400_032L,
            // ModelScope publishes the LFS object hash in X-Linked-ETag for this immutable revision.
            expectedSha256 = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )

        // OpenBMB's own QAT GGUF, checked against its public LFS metadata. The architecture,
        // vocabulary and ChatML template are consumed by llama.cpp from the GGUF itself.
        val MiniCpm4HalfB = LocalModelPreset(
            id = "minicpm4-0.5b-qat-int4-gguf",
            url = "https://hf-mirror.com/openbmb/MiniCPM4-0.5B-QAT-Int4-GGUF/resolve/4d70679dbea99c0dfa7bef0c6fa1bffc25997246/MiniCPM4-0.5B-QAT-Int4_gptq_aware_q4_0.gguf",
            fallbackUrls = listOf("https://huggingface.co/openbmb/MiniCPM4-0.5B-QAT-Int4-GGUF/resolve/4d70679dbea99c0dfa7bef0c6fa1bffc25997246/MiniCPM4-0.5B-QAT-Int4_gptq_aware_q4_0.gguf"),
            expectedSizeBytes = 265_307_040L,
            expectedSha256 = "fa4ad3f448355578ce5e4021204be319e5a3cb665fb173607f92bc139c96a290",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
            displayName = "MiniCPM 4 0.5B · 面壁 · GGUF",
        )

        val Qwen3OnePointSevenB = LocalModelPreset(
            id = "qwen3-1.7b-litert-lm",
            url = "https://modelscope.cn/models/litert-community/Qwen3-1.7B/resolve/master/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/Qwen3-1.7B/resolve/main/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
            ),
            expectedSizeBytes = 977_184_032L,
            expectedSha256 = "2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )

        val Qwen25OnePointFiveB = LocalModelPreset(
            id = "qwen2.5-1.5b-instruct-gguf",
            url = "https://modelscope.cn/models/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/master/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            fallbackUrls = listOf(
                "https://hf-mirror.com/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            ),
            expectedSizeBytes = 1_117_320_736L,
            expectedSha256 = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )

        val Qwen25ThreeB = LocalModelPreset(
            id = "qwen2.5-3b-instruct-gguf",
            url = "https://modelscope.cn/models/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/master/qwen2.5-3b-instruct-q4_k_m.gguf",
            fallbackUrls = listOf(
                "https://hf-mirror.com/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            ),
            expectedSizeBytes = 2_104_932_768L,
            expectedSha256 = "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )

        val Qwen3FourB = LocalModelPreset(
            id = "qwen3-4b-litert-lm",
            url = "https://modelscope.cn/models/litert-community/Qwen3-4B/resolve/master/qwen3_4b_mixed_int4.litertlm",
            fallbackUrls = listOf(
                "https://hf-mirror.com/litert-community/Qwen3-4B/resolve/main/qwen3_4b_mixed_int4.litertlm",
            ),
            expectedSizeBytes = 2_272_935_936L,
            expectedSha256 = "4877b236f09c0b519958612afeb3c6fc6575c7ce56080d0d3a5406150e0ff9ce",
            license = "Apache-2.0",
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )

        val ZipformerChineseOnnx = LocalModelPreset("zipformer-zh-14m-onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23-mobile.tar.bz2",
            fallbackUrls = listOf("https://ghproxy.net/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23-mobile.tar.bz2"),
            expectedSizeBytes = 54_344_380, expectedSha256 = "d394cab72b17f788b8b09ffc610f5f070e610fecf022eedca2eae9e38be4f20a",
            license = "见模型仓库", inputModalities = listOf("audio"), outputModalities = listOf("text"), displayName = "Zipformer 14M 中文 · ONNX")
        val SenseVoiceOnnx = LocalModelPreset("sensevoice-small-int8-onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09.tar.bz2",
            fallbackUrls = listOf("https://ghproxy.net/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09.tar.bz2"),
            expectedSizeBytes = 165_783_878, expectedSha256 = "7305f7905bfcf77fa0b39388a313f3da35c68d971661a65475b56fb2162c8e63",
            license = "见模型仓库", inputModalities = listOf("audio"), outputModalities = listOf("text"), displayName = "SenseVoice Small 多语种 · ONNX")
        val WhisperTinyOnnx = LocalModelPreset("whisper-tiny-onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.tar.bz2",
            fallbackUrls = listOf("https://ghproxy.net/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.tar.bz2"),
            expectedSizeBytes = 116_204_861, expectedSha256 = "c46116994e539aa165266d96b325252728429c12535eb9d8b6a2b10f129e66b1",
            license = "MIT", inputModalities = listOf("audio"), outputModalities = listOf("text"), displayName = "Whisper Tiny 多语种 · ONNX")
        val VitsChineseOnnx = LocalModelPreset("vits-aishell3-zh-onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-icefall-zh-aishell3.tar.bz2",
            fallbackUrls = listOf("https://ghproxy.net/https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-icefall-zh-aishell3.tar.bz2"),
            expectedSizeBytes = 31_559_701, expectedSha256 = "ab468db3a3308cdd861495e0db2f25d79418a0c00639f74944c7cdf5dd8c6ec1",
            license = "见模型仓库", inputModalities = listOf("text"), outputModalities = listOf("audio"), displayName = "VITS 中文多音色 · ONNX")
        val KokoroOnnx = LocalModelPreset("kokoro-multi-onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2",
            fallbackUrls = listOf("https://ghproxy.net/https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2"),
            expectedSizeBytes = 349_886_476, expectedSha256 = "60703707bc05ccd48d60e1eb723f38b07d6e474795a0b6a588d7220400e0f7a4",
            license = "Apache-2.0", inputModalities = listOf("text"), outputModalities = listOf("audio"), displayName = "Kokoro 多语种多音色 · ONNX")

        val all = listOf(
            Qwen3DynamicInt4,
            Gemma3OneBInt4,
            Gemma4E2B,
            Gemma4E4B,
            Gemma3nE2B,
            Kokoro82M,
            KokoroCpu,
            PocketTts100M,
            Phonon31M,
            ParakeetTdt06B,
            Qwen3Asr06B,
            MoonshineTiny,
            ZipformerChineseOnnx,
            SenseVoiceOnnx,
            WhisperTinyOnnx,
            VitsChineseOnnx,
            KokoroOnnx,
            EmbeddingGemma2,
            Qwen3NpuSm8650,
            Qwen25Small,
            MiniCpm4HalfB,
            Qwen3OnePointSevenB,
            Qwen25OnePointFiveB,
            Qwen25ThreeB,
            Qwen3FourB,
        )

        /** Curated catalog shown in the store UI: removes superseded/redundant entries while keeping `all` intact for URL/SHA resolution. */
        val featured = listOf(
            Qwen3DynamicInt4,
            MiniCpm4HalfB,
            Qwen3OnePointSevenB,
            Qwen3FourB,
            Qwen3NpuSm8650,
            Gemma4E2B,
            Gemma4E4B,
            SenseVoiceOnnx,
            Qwen3Asr06B,
            ZipformerChineseOnnx,
            ParakeetTdt06B,
            KokoroOnnx,
            Kokoro82M,
            VitsChineseOnnx,
            EmbeddingGemma2,
        )
    }
}
