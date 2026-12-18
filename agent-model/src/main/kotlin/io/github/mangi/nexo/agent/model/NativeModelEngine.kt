package io.github.mangi.nexo.agent.model

enum class NativeModelEngine(val runtimeId: String) {
    LITERT_LM("litert-lm@0.19.1"),
    LLAMA_CPP("llama.cpp@iris-2.4.5"),
    MNN("mnn@iris-2.4.5"),
}
