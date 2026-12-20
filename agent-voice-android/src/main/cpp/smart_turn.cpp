// Whisper feature extraction follows Pipecat's BSD-2-Clause implementation,
// derived from Hugging Face Transformers (Apache-2.0).
#include <jni.h>
#include <dlfcn.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstdint>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include "onnxruntime_c_api.h"

namespace {
constexpr int kSamples = 128000;
constexpr int kFft = 400;
constexpr int kFrames = 800;
constexpr int kMels = 80;
constexpr double kPi = 3.14159265358979323846;
using Complex = std::complex<double>;

// Every subtransform divides 400. Reuse the same roots and scratch storage for
// all 800 frames instead of computing trigonometric functions in the inner loop.
const std::array<Complex, kFft>& roots() {
    static const auto table = [] {
        std::array<Complex, kFft> values{};
        for (int i = 0; i < kFft; ++i) {
            const double phase = -2 * kPi * i / kFft;
            values[i] = Complex(std::cos(phase), std::sin(phase));
        }
        return values;
    }();
    return table;
}

void fft(const Complex* input, int stride, Complex* output, Complex* scratch, int n) {
    if (n == 1) { output[0] = input[0]; return; }
    const int factor = n % 2 == 0 ? 2 : 5;
    const int sub = n / factor;
    for (int j = 0; j < factor; ++j)
        fft(input + j * stride, stride * factor, scratch + j * sub, output + j * sub, sub);
    const auto& table = roots();
    for (int k = 0; k < n; ++k) {
        Complex sum = scratch[k % sub];
        for (int j = 1; j < factor; ++j) {
            sum += scratch[j * sub + k % sub] * table[(j * k * stride) % kFft];
        }
        output[k] = sum;
    }
}

double melToHz(double mel) {
    return mel < 15 ? 200 * mel / 3 : 1000 * std::exp((mel - 15) * std::log(6.4) / 27);
}

std::vector<float> features(const std::vector<float>& audio) {
    std::vector<float> x(kSamples, 0);
    const size_t count = std::min(audio.size(), static_cast<size_t>(kSamples));
    std::copy(audio.end() - count, audio.end(), x.end() - count);
    double sum = 0;
    for (float v : x) sum += v;
    float mean = static_cast<float>(sum / kSamples);
    double variance = 0;
    for (float v : x) {
        float difference = v - mean;
        variance += difference * difference;
    }
    float scale = 1.0f / std::sqrt(static_cast<float>(variance / kSamples) + 1e-7f);
    for (float& v : x) v = (v - mean) * scale;

    std::array<double, 82> hz{};
    double maxMel = 15 + std::log(8.0) * 27 / std::log(6.4);
    for (int i = 0; i < 82; ++i) hz[i] = melToHz(maxMel * i / 81);
    std::array<std::array<double, 201>, kMels> filters{};
    for (int m = 0; m < kMels; ++m) {
        for (int f = 0; f <= 200; ++f) {
            double freq = f * 40.0;
            filters[m][f] = std::max(0.0, std::min((freq - hz[m]) / (hz[m + 1] - hz[m]),
                (hz[m + 2] - freq) / (hz[m + 2] - hz[m + 1]))) * 2 / (hz[m + 2] - hz[m]);
        }
    }
    std::array<double, kFft> window{};
    for (int i = 0; i < kFft; ++i) window[i] = 0.5 - 0.5 * std::cos(2 * kPi * i / kFft);
    std::vector<float> result(kMels * kFrames);
    double maximum = -1e30;
    std::array<Complex, kFft> scratch{};
    for (int frame = 0; frame < kFrames; ++frame) {
        std::array<Complex, kFft> input{}, spectrum{};
        for (int i = 0; i < kFft; ++i) {
            int index = frame * 160 + i - 200;
            if (index < 0) index = -index;
            if (index >= kSamples) index = 2 * kSamples - 2 - index;
            input[i] = x[index] * window[i];
        }
        fft(input.data(), 1, spectrum.data(), scratch.data(), kFft);
        std::array<double, 201> power{};
        for (int f = 0; f <= 200; ++f) power[f] = std::norm(spectrum[f]);
        for (int m = 0; m < kMels; ++m) {
            double sum = 0;
            for (int f = 0; f <= 200; ++f) sum += filters[m][f] * power[f];
            double value = std::log10(std::max(sum, 1e-10));
            result[m * kFrames + frame] = static_cast<float>(value);
            maximum = std::max(maximum, value);
        }
    }
    for (float& value : result) value = static_cast<float>((std::max<double>(value, maximum - 8) + 4) / 4);
    return result;
}

struct Runtime {
    void* library = nullptr;
    const OrtApi* api = nullptr;
    OrtEnv* env = nullptr;
    OrtSession* session = nullptr;
    OrtMemoryInfo* memory = nullptr;
    std::string outputName;
    ~Runtime() {
        if (api) {
            if (memory) api->ReleaseMemoryInfo(memory);
            if (session) api->ReleaseSession(session);
            if (env) api->ReleaseEnv(env);
        }
        if (library) dlclose(library);
    }
    void check(OrtStatus* status) {
        if (status) {
            std::string message = api->GetErrorMessage(status);
            api->ReleaseStatus(status);
            throw std::runtime_error(message);
        }
    }
    void init(const char* path) {
        library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
        if (!library) throw std::runtime_error(dlerror());
        auto getBase = reinterpret_cast<const OrtApiBase* (*)()>(dlsym(library, "OrtGetApiBase"));
        if (!getBase || !(api = getBase()->GetApi(ORT_API_VERSION))) throw std::runtime_error("ONNX Runtime API unavailable");
        check(api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "nexo-smart-turn", &env));
        OrtSessionOptions* options = nullptr;
        check(api->CreateSessionOptions(&options));
        try {
            check(api->SetIntraOpNumThreads(options, 1));
            check(api->SetInterOpNumThreads(options, 1));
            check(api->SetSessionGraphOptimizationLevel(options, ORT_ENABLE_ALL));
            check(api->CreateSession(env, path, options, &session));
        } catch (...) { api->ReleaseSessionOptions(options); throw; }
        api->ReleaseSessionOptions(options);
        check(api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &memory));
        OrtAllocator* allocator = nullptr;
        check(api->GetAllocatorWithDefaultOptions(&allocator));
        char* name = nullptr;
        check(api->SessionGetOutputName(session, 0, allocator, &name));
        outputName = name;
        allocator->Free(allocator, name);
    }
    float predict(const std::vector<float>& audio) {
        auto data = features(audio);
        const int64_t shape[] = {1, kMels, kFrames};
        OrtValue* input = nullptr;
        OrtValue* output = nullptr;
        check(api->CreateTensorWithDataAsOrtValue(memory, data.data(), data.size() * sizeof(float), shape, 3,
                                                 ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &input));
        try {
            const char* inputName = "input_features";
            const char* outputNames[] = {outputName.c_str()};
            check(api->Run(session, nullptr, &inputName, const_cast<const OrtValue* const*>(&input), 1, outputNames, 1, &output));
            float* probability = nullptr;
            check(api->GetTensorMutableData(output, reinterpret_cast<void**>(&probability)));
            float result = probability[0];
            if (!std::isfinite(result)) throw std::runtime_error("Invalid Smart Turn output");
            api->ReleaseValue(output);
            api->ReleaseValue(input);
            return result;
        } catch (...) {
            if (output) api->ReleaseValue(output);
            api->ReleaseValue(input);
            throw;
        }
    }
};
void throwJava(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, message);
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_mangi_nexo_agent_voice_SmartTurnRuntime_nativeCreate(JNIEnv* env, jobject, jstring path) {
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (!chars) return 0;
    try {
        auto runtime = std::make_unique<Runtime>();
        runtime->init(chars);
        env->ReleaseStringUTFChars(path, chars);
        return reinterpret_cast<jlong>(runtime.release());
    } catch (const std::exception& e) {
        env->ReleaseStringUTFChars(path, chars);
        throwJava(env, e.what());
        return 0;
    }
}
extern "C" JNIEXPORT jfloat JNICALL
Java_io_github_mangi_nexo_agent_voice_SmartTurnRuntime_nativePredict(JNIEnv* env, jobject, jlong handle, jfloatArray samples) {
    try {
        jsize size = env->GetArrayLength(samples);
        jsize count = std::min(size, static_cast<jsize>(kSamples));
        std::vector<float> audio(count);
        env->GetFloatArrayRegion(samples, size - count, count, audio.data());
        if (env->ExceptionCheck()) return 0;
        return reinterpret_cast<Runtime*>(handle)->predict(audio);
    } catch (const std::exception& e) { throwJava(env, e.what()); return 0; }
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_mangi_nexo_agent_voice_SmartTurnRuntime_nativeClose(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Runtime*>(handle);
}
