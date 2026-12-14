#include "llama.h"
#include "ggml-backend.h"

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <sys/system_properties.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {

constexpr const char * kLogTag = "KomaLlama";
constexpr int kGrammarFastTopK = 256;

using Model = std::unique_ptr<llama_model, decltype(&llama_model_free)>;
using Context = std::unique_ptr<llama_context, decltype(&llama_free)>;
using Sampler = std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)>;

void android_log_callback(ggml_log_level level, const char * text, void *) {
    if (!text) return;
    int prio = ANDROID_LOG_DEBUG;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
        case GGML_LOG_LEVEL_WARN:  prio = ANDROID_LOG_WARN;  break;
        case GGML_LOG_LEVEL_INFO:  prio = ANDROID_LOG_INFO;  break;
        default: return;
    }
    __android_log_print(prio, kLogTag, "%s", text);
}

std::string utf8(JNIEnv * env, jbyteArray bytes) {
    if (!bytes) return {};
    const jsize len = env->GetArrayLength(bytes);
    if (len <= 0) return {};
    std::string s(static_cast<size_t>(len), '\0');
    env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte *>(s.data()));
    return s;
}

int detect_perf_threads() {
    std::vector<long long> freqs;
    freqs.reserve(16);
    for (int cpu = 0; cpu < 16; ++cpu) {
        std::ifstream f("/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpufreq/cpuinfo_max_freq");
        long long freq = 0;
        if (f >> freq && freq > 0) {
            freqs.push_back(freq);
        }
    }
    if (freqs.empty()) return 4;
    const long long max_freq = *std::max_element(freqs.begin(), freqs.end());
    const long long threshold = (max_freq * 72) / 100;
    int perf_cores = 0;
    for (long long freq : freqs) {
        if (freq >= threshold) ++perf_cores;
    }
    return std::clamp(perf_cores, 2, 6);
}

bool is_mali_gpu_device() {
    char prop[PROP_VALUE_MAX] = {};
    for (const char * key : {"ro.hardware.vulkan", "ro.hardware.egl", "ro.board.platform"}) {
        prop[0] = '\0';
        if (__system_property_get(key, prop) > 0) {
            std::string v(prop);
            std::transform(v.begin(), v.end(), v.begin(), ::tolower);
            if (v.find("mali") != std::string::npos ||
                v.find("immortalis") != std::string::npos ||
                v.find("zuma") != std::string::npos) {
                return true;
            }
        }
    }
    return false;
}

void init_backends() {
    static std::once_flag once;
    std::call_once(once, [] {
        llama_log_set(android_log_callback, nullptr);
        // Yield shared mobile GPU queues to Android SurfaceFlinger/HWUI and eliminate 100% CPU
        // busy-spin fence waiting in ggml-vulkan (overwrite=0 preserves explicit test overrides).
        setenv("GGML_VK_LOW_PRIORITY", "1", 0);
        setenv("GGML_VK_NO_SPIN_WAIT", "1", 0);
        const bool is_mali = is_mali_gpu_device();
        if (is_mali) {
            // Mali-G715 (Pixel Tensor G4) cooperative-matrix Vulkan shaders cause severe prefill
            // slowdowns / garbled output on longer prompts; disable coopmat and keep submits small
            // before loading ggml-vulkan.
            setenv("GGML_VK_DISABLE_COOPMAT", "1", 0);
            setenv("GGML_VK_MAX_NODES_PER_SUBMIT", "16", 0);
        }
        __android_log_print(
            ANDROID_LOG_INFO, kLogTag,
            "Vulkan env defaults: LOW_PRIORITY=%s NO_SPIN_WAIT=%s mali=%d DISABLE_COOPMAT=%s MAX_NODES=%s "
            "MALI_MV_MAX_N=%s MALI_MV_CHUNK=%s MALI_ROLL_BK=%s MALI_TUNE_S=%s VK_UBATCH=%s",
            getenv("GGML_VK_LOW_PRIORITY") ? getenv("GGML_VK_LOW_PRIORITY") : "(unset)",
            getenv("GGML_VK_NO_SPIN_WAIT") ? getenv("GGML_VK_NO_SPIN_WAIT") : "(unset)",
            is_mali ? 1 : 0,
            getenv("GGML_VK_DISABLE_COOPMAT") ? getenv("GGML_VK_DISABLE_COOPMAT") : "(unset)",
            getenv("GGML_VK_MAX_NODES_PER_SUBMIT") ? getenv("GGML_VK_MAX_NODES_PER_SUBMIT") : "(unset)",
            getenv("GGML_VK_MALI_MV_MAX_N") ? getenv("GGML_VK_MALI_MV_MAX_N") : "(default)",
            getenv("GGML_VK_MALI_MV_CHUNK") ? getenv("GGML_VK_MALI_MV_CHUNK") : "(default)",
            getenv("GGML_VK_MALI_ROLL_BK") ? getenv("GGML_VK_MALI_ROLL_BK") : "(default)",
            getenv("GGML_VK_MALI_TUNE_S_TILE") ? getenv("GGML_VK_MALI_TUNE_S_TILE") : "(default)",
            getenv("KOMA_VK_UBATCH") ? getenv("KOMA_VK_UBATCH") : "(default)");
#ifdef GGML_BACKEND_DL
        Dl_info info{};
        if (dladdr(reinterpret_cast<void *>(&init_backends), &info) != 0 && info.dli_fname != nullptr) {
            std::string path(info.dli_fname);
            const size_t slash = path.find_last_of('/');
            if (slash != std::string::npos && path.find('!') == std::string::npos) {
                const std::string dir = path.substr(0, slash);
                __android_log_print(ANDROID_LOG_INFO, kLogTag, "Loading ggml backends from %s", dir.c_str());
                ggml_backend_load_all_from_path(dir.c_str());
            }
        }
        // Fallback if APK native libs were not extracted onto disk (extractNativeLibs=false).
        if (ggml_backend_dev_count() == 0) {
            static const char * kCpuCandidates[] = {
                "libggml-cpu-android_armv9.2_2.so",
                "libggml-cpu-android_armv9.2_1.so",
                "libggml-cpu-android_armv9.0_1.so",
                "libggml-cpu-android_armv8.6_1.so",
                "libggml-cpu-android_armv8.2_2.so",
                "libggml-cpu-android_armv8.2_1.so",
                "libggml-cpu-android_armv8.0_1.so",
                "libggml-cpu.so",
            };
            ggml_backend_load("libggml-opencl.so");
            ggml_backend_load("libggml-vulkan.so");
            int best_score = 0;
            const char * best_lib = nullptr;
            for (const char * lib : kCpuCandidates) {
                void * h = dlopen(lib, RTLD_NOW | RTLD_LOCAL);
                if (!h) continue;
                auto score_fn = reinterpret_cast<int (*)()>(dlsym(h, "ggml_backend_score"));
                const int score = score_fn ? score_fn() : 1;
                dlclose(h);
                if (score > best_score) {
                    best_score = score;
                    best_lib = lib;
                }
            }
            if (best_lib) {
                __android_log_print(ANDROID_LOG_INFO, kLogTag, "Fallback loaded CPU backend: %s (score=%d)", best_lib, best_score);
                ggml_backend_load(best_lib);
            }
        }
#endif
        llama_backend_init();
        const size_t n_dev = ggml_backend_dev_count();
        for (size_t i = 0; i < n_dev; ++i) {
            ggml_backend_dev_t dev = ggml_backend_dev_get(i);
            __android_log_print(
                ANDROID_LOG_INFO, kLogTag, "ggml device[%zu]: %s (%s)",
                i, ggml_backend_dev_name(dev), ggml_backend_dev_description(dev));
        }
    });
}

ggml_backend_dev_t find_adreno_opencl_device() {
    init_backends();
    const size_t n_dev = ggml_backend_dev_count();
    for (size_t i = 0; i < n_dev; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (ggml_backend_dev_type(dev) == GGML_BACKEND_DEVICE_TYPE_GPU) {
            const char * name = ggml_backend_dev_name(dev);
            const char * desc = ggml_backend_dev_description(dev);
            std::string n = name ? name : "";
            std::string d = desc ? desc : "";
            std::transform(d.begin(), d.end(), d.begin(), ::tolower);
            // ggml-opencl uses Adreno-tuned kernels; only offload on Qualcomm Adreno GPUs (skip Mali).
            if (n.find("OpenCL") != std::string::npos &&
                (d.find("adreno") != std::string::npos || d.find("qualcomm") != std::string::npos)) {
                return dev;
            }
        }
    }
    return nullptr;
}

ggml_backend_dev_t find_vulkan_gpu_device() {
    init_backends();
    const size_t n_dev = ggml_backend_dev_count();
    for (size_t i = 0; i < n_dev; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        const auto type = ggml_backend_dev_type(dev);
        if (type == GGML_BACKEND_DEVICE_TYPE_GPU || type == GGML_BACKEND_DEVICE_TYPE_IGPU) {
            const char * name = ggml_backend_dev_name(dev);
            const char * desc = ggml_backend_dev_description(dev);
            std::string n = name ? name : "";
            std::string d = desc ? desc : "";
            std::transform(d.begin(), d.end(), d.begin(), ::tolower);
            if (n.find("Vulkan") != std::string::npos &&
                d.find("llvmpipe") == std::string::npos &&
                d.find("swiftshader") == std::string::npos &&
                d.find("lavapipe") == std::string::npos) {
                return dev;
            }
        }
    }
    return nullptr;
}

bool has_opencl_gpu_device() {
    return find_adreno_opencl_device() != nullptr || find_vulkan_gpu_device() != nullptr;
}

void fill_candidates(const float * logits, int n_vocab, std::vector<llama_token_data> & out) {
    out.resize(static_cast<size_t>(n_vocab));
    for (int i = 0; i < n_vocab; ++i) {
        out[static_cast<size_t>(i)] = llama_token_data{i, logits[i], 0.0f};
    }
}

bool session_abort_callback(void * data) {
    auto * flag = static_cast<std::atomic<bool> *>(data);
    return flag && flag->load(std::memory_order_acquire);
}

struct Session {
    // Declared before model/ctx so cancelled strictly outlives ctx's abort callback during destruction.
    std::atomic<bool> cancelled{false};
    Model model{nullptr, llama_model_free};
    Context ctx{nullptr, llama_free};
    std::mutex run_mu;
    int active_backend{0}; // 0 = LLAMA_CPU, 1 = LLAMA_OPENCL, 2 = LLAMA_VULKAN
    std::atomic<int> desired_threads{0};
    std::atomic<int> desired_threads_batch{0};
    std::atomic<int> token_delay_ms{0};
    int applied_threads{0};
    int applied_threads_batch{0};

    std::vector<llama_token> prefix_tokens;
    std::vector<uint8_t> prefix_partial_state;
    std::vector<llama_token> kv_tokens;
    bool prefix_ready{false};
    bool is_pure_kv_model{false};

    ~Session() {
        if (ctx) {
            llama_set_abort_callback(ctx.get(), nullptr, nullptr);
        }
    }

    Session(const std::string & path, int requested_ctx, bool prefer_gpu, bool allow_repack) {
        init_backends();
        ggml_backend_dev_t adreno_dev = prefer_gpu ? find_adreno_opencl_device() : nullptr;
        ggml_backend_dev_t vulkan_dev = prefer_gpu ? find_vulkan_gpu_device() : nullptr;
        ggml_backend_dev_t cpu_dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);

        auto try_init = [&](ggml_backend_dev_t dev, int backend_code, ggml_type type_k, ggml_type type_v) -> bool {
            const bool is_gpu = backend_code != 0;
            auto mp = llama_model_default_params();
            ggml_backend_dev_t devs[2] = { dev, nullptr };
            if (devs[0] != nullptr) {
                mp.devices = devs;
            }
            mp.n_gpu_layers = is_gpu ? 999 : 0;
            mp.load_mode = LLAMA_LOAD_MODE_MMAP;
            // On GPU offload, skip CPU weight repack buffers to save 1.1-1.4 GB RAM & load time;
            // on CPU, allow_repack respects device RAM budget.
            mp.use_extra_bufts = is_gpu ? false : allow_repack;
            Model m(llama_model_load_from_file(path.c_str(), mp), llama_model_free);
            if (!m) return false;

            auto cp = llama_context_default_params();
            const int train_ctx = llama_model_n_ctx_train(m.get());
            int n_ctx = requested_ctx > 0 ? requested_ctx : 2048;
            if (train_ctx > 0 && n_ctx > train_ctx) n_ctx = train_ctx;
            cp.n_ctx = static_cast<uint32_t>(n_ctx);
            const bool is_vulkan = (backend_code == 2);
            // Shorter Vulkan microbatches keep each mobile GPU prefill dispatch under a few ms.
            cp.n_batch = is_vulkan ? 256 : 512;
            cp.n_ubatch = is_vulkan ? 64 : 256;
            if (is_vulkan) {
                if (const char * ub_env = getenv("KOMA_VK_UBATCH"); ub_env && ub_env[0] != '\0') {
                    char * end = nullptr;
                    const long v = strtol(ub_env, &end, 10);
                    if (end != ub_env && *end == '\0' && v >= 1) {
                        cp.n_ubatch = static_cast<uint32_t>(
                            std::clamp<long>(v, 1L, static_cast<long>(cp.n_batch)));
                    }
                }
            }
            const int threads = detect_perf_threads();
            cp.n_threads = threads;
            cp.n_threads_batch = threads;
            cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
            cp.type_k = type_k;
            cp.type_v = type_v;

            Context c(llama_init_from_model(m.get(), cp), llama_free);
            if (!c) return false;

            model = std::move(m);
            ctx = std::move(c);
            active_backend = backend_code;
            is_pure_kv_model = !llama_model_is_recurrent(model.get()) && !llama_model_is_hybrid(model.get());
            applied_threads = threads;
            applied_threads_batch = threads;
            desired_threads.store(threads, std::memory_order_relaxed);
            desired_threads_batch.store(threads, std::memory_order_relaxed);
            llama_set_abort_callback(ctx.get(), session_abort_callback, &cancelled);
            const char * bname = backend_code == 2 ? "VULKAN" : (backend_code == 1 ? "OPENCL" : "CPU");
            __android_log_print(
                ANDROID_LOG_INFO, kLogTag,
                "Session ready: backend=%s threads=%d n_ctx=%u n_batch=%u n_ubatch=%u kv=(%d,%d) pure_kv=%d repack=%d",
                bname, threads, cp.n_ctx, cp.n_batch, cp.n_ubatch, (int)type_k, (int)type_v,
                is_pure_kv_model ? 1 : 0, mp.use_extra_bufts ? 1 : 0);
            return true;
        };

        bool ok = false;
        if (adreno_dev != nullptr) {
            ok = try_init(adreno_dev, 1, GGML_TYPE_Q8_0, GGML_TYPE_Q8_0)
                || try_init(adreno_dev, 1, GGML_TYPE_Q8_0, GGML_TYPE_F16);
        }
        if (!ok && vulkan_dev != nullptr) {
            // Prefer F16 KV on Vulkan (especially Mali): in ggml-vulkan.cpp, F16 unlocks fused
            // RoPE+SET_ROWS writes (ggml_vk_can_fuse_rope_set_rows rejects Q8_0), skips per-layer
            // Q8_0->F16 prefill scratch/dequant-transpose (use_dequant_kv), and runs Mali's native
            // FP16 FA_SCALAR shader directly (~50-130 MB KV at n_ctx=2048). Fallback to Q8_0 if OOM.
            ok = try_init(vulkan_dev, 2, GGML_TYPE_F16, GGML_TYPE_F16)
                || try_init(vulkan_dev, 2, GGML_TYPE_Q8_0, GGML_TYPE_Q8_0);
        }
        if (!ok) {
            ok = try_init(cpu_dev, 0, GGML_TYPE_Q8_0, GGML_TYPE_Q8_0)
                || try_init(cpu_dev, 0, GGML_TYPE_Q8_0, GGML_TYPE_F16)
                || try_init(cpu_dev, 0, GGML_TYPE_F16, GGML_TYPE_F16);
        }
        if (!ok) {
            throw std::runtime_error("Cannot load GGUF model or allocate llama.cpp context");
        }
    }

    void set_threads(int n_threads, int n_threads_batch) {
        const int t = std::clamp(n_threads, 1, 16);
        const int tb = std::clamp(n_threads_batch, 1, 16);
        desired_threads.store(t, std::memory_order_release);
        desired_threads_batch.store(tb, std::memory_order_release);
        if (run_mu.try_lock()) {
            std::lock_guard<std::mutex> guard(run_mu, std::adopt_lock);
            apply_pending_threads_locked();
        }
    }

    void apply_pending_threads_locked() {
        const int t = desired_threads.load(std::memory_order_acquire);
        const int tb = desired_threads_batch.load(std::memory_order_acquire);
        if (ctx && t > 0 && tb > 0 && (t != applied_threads || tb != applied_threads_batch)) {
            llama_set_n_threads(ctx.get(), static_cast<int32_t>(t), static_cast<int32_t>(tb));
            applied_threads = t;
            applied_threads_batch = tb;
        }
    }

    void set_token_delay_ms(int delay_ms) {
        token_delay_ms.store(std::clamp(delay_ms, 0, 200), std::memory_order_release);
    }

    void sleep_cancellable_ms(JNIEnv * env, jobject thread, jmethodID isInterrupted) const {
        const auto start = std::chrono::steady_clock::now();
        for (;;) {
            check_cancelled(env, thread, isInterrupted);
            const int target_ms = token_delay_ms.load(std::memory_order_acquire);
            if (target_ms <= 0) break;
            const int64_t elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now() - start).count();
            const int64_t remaining = static_cast<int64_t>(target_ms) - elapsed_ms;
            if (remaining <= 0) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(std::min<int64_t>(remaining, 5)));
        }
    }

    void check_cancelled(JNIEnv * env, jobject thread, jmethodID isInterrupted) const {
        if (cancelled.load(std::memory_order_acquire)) {
            throw std::runtime_error("Translation cancelled");
        }
        if (env && thread && isInterrupted && env->CallBooleanMethod(thread, isInterrupted)) {
            throw std::runtime_error("Translation cancelled");
        }
    }

    bool decode_tokens(
        const llama_token * toks,
        int n_tokens,
        int start_pos,
        bool request_last_logit,
        JNIEnv * env,
        jobject thread,
        jmethodID isInterrupted
    ) {
        const int batch_cap = std::max(1, static_cast<int>(llama_n_batch(ctx.get())));
        llama_batch batch = llama_batch_init(std::min(batch_cap, std::max(1, n_tokens)), 0, 1);
        struct BatchGuard {
            llama_batch & b;
            ~BatchGuard() { llama_batch_free(b); }
        } guard{batch};

        for (int offset = 0; offset < n_tokens; offset += batch_cap) {
            check_cancelled(env, thread, isInterrupted);
            const int chunk = std::min(batch_cap, n_tokens - offset);
            batch.n_tokens = chunk;
            for (int j = 0; j < chunk; ++j) {
                batch.token[j] = toks[offset + j];
                batch.pos[j] = start_pos + offset + j;
                batch.n_seq_id[j] = 1;
                batch.seq_id[j][0] = 0;
                batch.logits[j] = (request_last_logit && (offset + j == n_tokens - 1)) ? 1 : 0;
            }
            if (llama_decode(ctx.get(), batch) != 0) {
                check_cancelled(env, thread, isInterrupted);
                return false;
            }
        }
        return true;
    }

    bool snapshot_partial_prefix_state() {
        prefix_partial_state.clear();
        const size_t state_size = llama_state_seq_get_size_ext(ctx.get(), 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
        if (state_size == 0) return true;
        prefix_partial_state.resize(state_size);
        const size_t written = llama_state_seq_get_data_ext(
            ctx.get(), prefix_partial_state.data(), state_size, 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
        if (written != state_size) {
            prefix_partial_state.clear();
            return false;
        }
        return true;
    }

    bool prepare_prefix(const std::string & prefix) {
        std::lock_guard<std::mutex> guard(run_mu);
        cancelled.store(false, std::memory_order_release);
        apply_pending_threads_locked();
        prefix_tokens.clear();
        prefix_partial_state.clear();
        kv_tokens.clear();
        prefix_ready = false;
        llama_memory_clear(llama_get_memory(ctx.get()), true);

        if (prefix.empty()) return true;

        const auto * vocab = llama_model_get_vocab(model.get());
        const int capacity = static_cast<int>(llama_n_ctx(ctx.get()));
        std::vector<llama_token> tokens(static_cast<size_t>(capacity));
        const int n = llama_tokenize(
            vocab, prefix.data(), static_cast<int32_t>(prefix.size()),
            tokens.data(), capacity, /*add_special=*/true, /*parse_special=*/true);
        if (n <= 0 || n >= capacity - 128) {
            return false;
        }
        if (!decode_tokens(tokens.data(), n, 0, /*request_last_logit=*/false, nullptr, nullptr, nullptr)) {
            llama_memory_clear(llama_get_memory(ctx.get()), true);
            return false;
        }
        snapshot_partial_prefix_state();
        prefix_tokens.assign(tokens.begin(), tokens.begin() + n);
        if (is_pure_kv_model) {
            kv_tokens = prefix_tokens;
        }
        prefix_ready = true;
        __android_log_print(
            ANDROID_LOG_INFO, kLogTag,
            "Prefix cached: %d tokens, partial_state=%zu bytes, pure_kv=%d",
            n, prefix_partial_state.size(), is_pure_kv_model ? 1 : 0);
        return true;
    }

    int restore_prefix(bool & reused, JNIEnv * env, jobject thread, jmethodID isInterrupted) {
        reused = false;
        auto mem = llama_get_memory(ctx.get());
        if (!prefix_ready || prefix_tokens.empty()) {
            kv_tokens.clear();
            llama_memory_clear(mem, true);
            return 0;
        }

        const llama_pos p_len = static_cast<llama_pos>(prefix_tokens.size());
        bool ok = true;
        if (!prefix_partial_state.empty()) {
            const size_t restored = llama_state_seq_set_data_ext(
                ctx.get(), prefix_partial_state.data(), prefix_partial_state.size(),
                0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
            ok = (restored == prefix_partial_state.size());
        }
        if (ok) {
            ok = llama_memory_seq_rm(mem, 0, p_len, -1);
        }
        if (ok && llama_memory_seq_pos_max(mem, 0) == p_len - 1) {
            reused = true;
            if (is_pure_kv_model) {
                kv_tokens = prefix_tokens;
            } else {
                kv_tokens.clear();
            }
            return static_cast<int>(prefix_tokens.size());
        }

        __android_log_print(ANDROID_LOG_WARN, kLogTag, "Prefix restore fallback: re-prefilling %zu tokens", prefix_tokens.size());
        kv_tokens.clear();
        llama_memory_clear(mem, true);
        if (!decode_tokens(prefix_tokens.data(), static_cast<int>(prefix_tokens.size()), 0, false, env, thread, isInterrupted)) {
            prefix_ready = false;
            prefix_tokens.clear();
            prefix_partial_state.clear();
            kv_tokens.clear();
            llama_memory_clear(mem, true);
            return 0;
        }
        snapshot_partial_prefix_state();
        if (is_pure_kv_model) {
            kv_tokens = prefix_tokens;
        }
        return static_cast<int>(prefix_tokens.size());
    }

    std::string generate(
        JNIEnv * env,
        jobject thread,
        const std::string & dynamic_prompt,
        const std::string & grammar,
        float temp,
        float min_p,
        float top_p,
        int top_k,
        float repeat_penalty,
        int repeat_last_n,
        float presence_penalty,
        float frequency_penalty,
        int seed,
        int max_tokens,
        int64_t stats_out[7],
        jobject progress_cb
    ) {
        std::lock_guard<std::mutex> guard(run_mu);
        cancelled.store(false, std::memory_order_release);
        apply_pending_threads_locked();
        jmethodID isInterrupted = nullptr;
        if (env && thread) {
            jclass cls = env->GetObjectClass(thread);
            if (cls) {
                isInterrupted = env->GetMethodID(cls, "isInterrupted", "()Z");
                env->DeleteLocalRef(cls);
            }
        }
        jmethodID onProgress = nullptr;
        if (env && progress_cb) {
            jclass cls = env->GetObjectClass(progress_cb);
            if (cls) {
                onProgress = env->GetMethodID(cls, "onProgress", "(II)V");
                env->DeleteLocalRef(cls);
            }
        }
        auto emit_progress = [&](int phase, int tokens) {
            if (env && progress_cb && onProgress) {
                env->CallVoidMethod(progress_cb, onProgress, static_cast<jint>(phase), static_cast<jint>(tokens));
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
            }
        };

        const auto * vocab = llama_model_get_vocab(model.get());
        const int n_vocab = llama_vocab_n_tokens(vocab);
        const int capacity = static_cast<int>(llama_n_ctx(ctx.get()));

        const auto t_prefill_start = std::chrono::steady_clock::now();
        auto mem = llama_get_memory(ctx.get());

        const bool has_prefix = prefix_ready && !prefix_tokens.empty();
        std::vector<llama_token> dyn_tokens(static_cast<size_t>(capacity));
        const int dyn_n = llama_tokenize(
            vocab, dynamic_prompt.data(), static_cast<int32_t>(dynamic_prompt.size()),
            dyn_tokens.data(), capacity, /*add_special=*/!has_prefix, /*parse_special=*/true);
        const int prefix_n = has_prefix ? static_cast<int>(prefix_tokens.size()) : 0;
        if (dyn_n <= 0 || prefix_n + dyn_n >= capacity - 16) {
            if (stats_out) {
                for (int i = 0; i < 7; ++i) stats_out[i] = 0;
                stats_out[2] = std::max(0, dyn_n);
                stats_out[4] = 0;
            }
            return {};
        }

        std::vector<llama_token> target_tokens;
        target_tokens.reserve(static_cast<size_t>(prefix_n + dyn_n));
        if (has_prefix) {
            target_tokens.insert(target_tokens.end(), prefix_tokens.begin(), prefix_tokens.end());
        }
        target_tokens.insert(target_tokens.end(), dyn_tokens.begin(), dyn_tokens.begin() + dyn_n);

        bool prefix_reused = false;
        int start_pos = 0;
        int lcp_reused = 0;
        bool used_lcp = false;

        // Automatic Longest Common Prefix (LCP) KV cache reuse for pure-KV models (including SWA
        // Transformers like PLaMo-3 2B where LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY snapshots SWA layers
        // while swa_full=true keeps all [0..pos_max] cells intact, verified via seq_pos_min == 0).
        // Recurrent/hybrid models fall through to restore_prefix() using partial_state snapshots.
        if (is_pure_kv_model && !kv_tokens.empty() && target_tokens.size() > 1) {
            const size_t max_match = std::min(kv_tokens.size(), target_tokens.size() - 1);
            size_t lcp = 0;
            while (lcp < max_match && kv_tokens[lcp] == target_tokens[lcp]) {
                ++lcp;
            }
            if (lcp > 0) {
                const llama_pos cur_min = llama_memory_seq_pos_min(mem, 0);
                const llama_pos cur_max = llama_memory_seq_pos_max(mem, 0);
                if (cur_min == 0 && cur_max >= static_cast<llama_pos>(lcp) - 1) {
                    const bool rm_ok = llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1);
                    if (rm_ok &&
                        llama_memory_seq_pos_min(mem, 0) == 0 &&
                        llama_memory_seq_pos_max(mem, 0) == static_cast<llama_pos>(lcp) - 1) {
                        used_lcp = true;
                        prefix_reused = true;
                        lcp_reused = static_cast<int>(lcp);
                        start_pos = lcp_reused;
                        kv_tokens.resize(lcp);
                    } else {
                        kv_tokens.clear();
                    }
                }
            }
        }

        if (!used_lcp) {
            start_pos = restore_prefix(prefix_reused, env, thread, isInterrupted);
            if (prefix_reused) {
                lcp_reused = start_pos;
            }
            if (has_prefix && start_pos == 0) {
                // Prefix restore fallback cleared prefix_tokens; re-tokenize dynamic_prompt standalone.
                const int standalone_n = llama_tokenize(
                    vocab, dynamic_prompt.data(), static_cast<int32_t>(dynamic_prompt.size()),
                    dyn_tokens.data(), capacity, /*add_special=*/true, /*parse_special=*/true);
                if (standalone_n <= 0 || standalone_n >= capacity - 16) {
                    if (stats_out) {
                        for (int i = 0; i < 7; ++i) stats_out[i] = 0;
                        stats_out[2] = std::max(0, standalone_n);
                        stats_out[4] = 0;
                    }
                    return {};
                }
                target_tokens.assign(dyn_tokens.begin(), dyn_tokens.begin() + standalone_n);
            }
        }

        const int total_prompt_tokens = static_cast<int>(target_tokens.size());
        const int decode_count = total_prompt_tokens - start_pos;
        if (decode_count <= 0) {
            kv_tokens.clear();
            throw std::runtime_error("Invalid prompt decode length");
        }

        try {
            if (!decode_tokens(
                    target_tokens.data() + start_pos, decode_count, start_pos,
                    /*request_last_logit=*/true, env, thread, isInterrupted)) {
                kv_tokens.clear();
                throw std::runtime_error("llama.cpp prompt decode failed");
            }
        } catch (...) {
            kv_tokens.clear();
            throw;
        }
        if (is_pure_kv_model) {
            kv_tokens = target_tokens;
        } else {
            kv_tokens.clear();
        }
        // Vulkan submits prompt prefill asynchronously; synchronize before stopping the prefill
        // timer and emitting phase-1 progress so prefill_ms reflects real GPU work instead of
        // leaking into decode_ms on the first llama_get_logits_ith() (which calls synchronize() anyway).
        if (active_backend == 2) {
            llama_synchronize(ctx.get());
            check_cancelled(env, thread, isInterrupted);
        }
        const auto t_prefill_end = std::chrono::steady_clock::now();
        emit_progress(1, 0);

        // Build main sampling chain WITHOUT grammar (grammar uses fast rejection-sampling below).
        // Put top_k BEFORE penalties (per llama.h:1584) so penalties never scan all 248k+ vocab tokens!
        Sampler chain(llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
        const int effective_top_k = (top_k > 0) ? top_k : 64;
        llama_sampler_chain_add(chain.get(), llama_sampler_init_top_k(effective_top_k));
        if (repeat_last_n > 0 && (repeat_penalty > 1.0f || frequency_penalty > 0.0f || presence_penalty > 0.0f)) {
            llama_sampler_chain_add(
                chain.get(),
                llama_sampler_init_penalties(n_vocab, repeat_last_n, repeat_penalty, frequency_penalty, presence_penalty)
            );
        }
        if (temp <= 0.0f) {
            llama_sampler_chain_add(chain.get(), llama_sampler_init_greedy());
        } else {
            if (top_p > 0.0f && top_p < 1.0f) {
                llama_sampler_chain_add(chain.get(), llama_sampler_init_top_p(top_p, 1));
            }
            if (min_p > 0.0f && min_p < 1.0f) {
                llama_sampler_chain_add(chain.get(), llama_sampler_init_min_p(min_p, 1));
            }
            llama_sampler_chain_add(chain.get(), llama_sampler_init_temp(temp));
            const uint32_t eff_seed = (seed == 0) ? LLAMA_DEFAULT_SEED : static_cast<uint32_t>(seed);
            llama_sampler_chain_add(chain.get(), llama_sampler_init_dist(eff_seed));
        }

        Sampler grmr(nullptr, llama_sampler_free);
        if (!grammar.empty()) {
            grmr.reset(llama_sampler_init_grammar(vocab, grammar.c_str(), "root"));
            if (!grmr) {
                throw std::runtime_error("Invalid GBNF translation grammar");
            }
        }

        const int token_budget = (max_tokens > 0) ? max_tokens : 512;
        const int max_pos = std::min(capacity, total_prompt_tokens + token_budget);

        std::vector<llama_token_data> candidates;
        candidates.reserve(static_cast<size_t>(n_vocab));
        std::string result;
        std::vector<char> piece_buf(256);

        llama_batch step_batch = llama_batch_init(1, 0, 1);
        struct StepBatchGuard {
            llama_batch & b;
            ~StepBatchGuard() { llama_batch_free(b); }
        } step_guard{step_batch};

        int cur_pos = total_prompt_tokens;
        int generated = 0;
        int64_t sample_us = 0;
        int grmr_rejects = 0;
        int grmr_full_scans = 0;

        for (; cur_pos < max_pos; ++cur_pos) {
            check_cancelled(env, thread, isInterrupted);
            apply_pending_threads_locked();
            const float * logits = llama_get_logits_ith(ctx.get(), -1);
            if (!logits) break;

            const auto t_sample_start = std::chrono::steady_clock::now();
            fill_candidates(logits, n_vocab, candidates);
            llama_token_data_array cur_p = {candidates.data(), candidates.size(), -1, false};
            llama_sampler_apply(chain.get(), &cur_p);
            if (cur_p.selected < 0 || static_cast<size_t>(cur_p.selected) >= cur_p.size) break;
            llama_token token = cur_p.data[cur_p.selected].id;

            if (grmr) {
                // Fast rejection-sampling check on the single sampled token.
                llama_token_data single = {token, 1.0f, 0.0f};
                llama_token_data_array single_arr = {&single, 1, -1, false};
                llama_sampler_apply(grmr.get(), &single_arr);
                if (!std::isfinite(single.logit)) {
                    ++grmr_rejects;
                    // Fast path: partial_sort top-256 logits and apply grammar only to those 256 tokens (~1000x faster).
                    fill_candidates(logits, n_vocab, candidates);
                    const int fast_k = std::min(n_vocab, kGrammarFastTopK);
                    std::partial_sort(
                        candidates.begin(),
                        candidates.begin() + fast_k,
                        candidates.end(),
                        [](const llama_token_data & a, const llama_token_data & b) { return a.logit > b.logit; });
                    llama_token_data_array fast_p = {candidates.data(), static_cast<size_t>(fast_k), -1, true};
                    llama_sampler_apply(grmr.get(), &fast_p);
                    // Compact surviving grammar-valid candidates so top_k/penalties never see -INFINITY entries.
                    size_t n_valid = 0;
                    for (int i = 0; i < fast_k; ++i) {
                        if (std::isfinite(candidates[static_cast<size_t>(i)].logit)) {
                            if (n_valid != static_cast<size_t>(i)) {
                                candidates[n_valid] = candidates[static_cast<size_t>(i)];
                            }
                            ++n_valid;
                        }
                    }
                    if (n_valid > 0) {
                        fast_p = {candidates.data(), n_valid, -1, false};
                        llama_sampler_apply(chain.get(), &fast_p);
                        if (fast_p.selected < 0 || static_cast<size_t>(fast_p.selected) >= fast_p.size) break;
                        token = fast_p.data[fast_p.selected].id;
                    } else {
                        // Full-vocab fallback ONLY if all top-256 tokens violated grammar.
                        ++grmr_full_scans;
                        fill_candidates(logits, n_vocab, candidates);
                        cur_p = {candidates.data(), candidates.size(), -1, false};
                        llama_sampler_apply(grmr.get(), &cur_p);
                        size_t n_valid_full = 0;
                        for (size_t i = 0; i < candidates.size(); ++i) {
                            if (std::isfinite(candidates[i].logit)) {
                                if (n_valid_full != i) {
                                    candidates[n_valid_full] = candidates[i];
                                }
                                ++n_valid_full;
                            }
                        }
                        if (n_valid_full == 0) break;
                        cur_p = {candidates.data(), n_valid_full, -1, false};
                        llama_sampler_apply(chain.get(), &cur_p);
                        if (cur_p.selected < 0 || static_cast<size_t>(cur_p.selected) >= cur_p.size) break;
                        token = cur_p.data[cur_p.selected].id;
                    }
                }
                llama_sampler_accept(grmr.get(), token);
            }
            llama_sampler_accept(chain.get(), token);
            sample_us += std::chrono::duration_cast<std::chrono::microseconds>(
                std::chrono::steady_clock::now() - t_sample_start).count();

            if (llama_vocab_is_eog(vocab, token)) break;

            ++generated;
            if (generated == 1 || (generated % 4) == 0) {
                emit_progress(1, generated);
            }
            int size = llama_token_to_piece(vocab, token, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
            if (size < 0) {
                piece_buf.resize(static_cast<size_t>(-size));
                size = llama_token_to_piece(vocab, token, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
            }
            if (size > 0) {
                result.append(piece_buf.data(), static_cast<size_t>(size));
            }
            // Note: size == 0 for non-EOG special tokens continues decoding rather than aborting JSON mid-stream.

            if (cur_pos + 1 < max_pos) {
                if (active_backend != 0 && token_delay_ms.load(std::memory_order_acquire) > 0) {
                    sleep_cancellable_ms(env, thread, isInterrupted);
                }
                step_batch.n_tokens = 1;
                step_batch.token[0] = token;
                step_batch.pos[0] = cur_pos;
                step_batch.n_seq_id[0] = 1;
                step_batch.seq_id[0][0] = 0;
                step_batch.logits[0] = 1;
                if (llama_decode(ctx.get(), step_batch) != 0) {
                    kv_tokens.clear();
                    check_cancelled(env, thread, isInterrupted);
                    throw std::runtime_error("llama.cpp token decode failed");
                }
                if (is_pure_kv_model) {
                    kv_tokens.push_back(token);
                }
            }
        }

        const auto t_decode_end = std::chrono::steady_clock::now();
        const int64_t prefill_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_prefill_end - t_prefill_start).count();
        const int64_t decode_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_decode_end - t_prefill_end).count();
        const int64_t sample_ms = sample_us / 1000;
        __android_log_print(
            ANDROID_LOG_INFO, kLogTag,
            "generate done: prefill=%lldms (new=%d reused=%d total=%d prefixReused=%d) decode=%lldms (%d tok) sample=%lldms grmrRejects=%d fullScans=%d",
            static_cast<long long>(prefill_ms), decode_count, lcp_reused, total_prompt_tokens, prefix_reused ? 1 : 0,
            static_cast<long long>(decode_ms), generated,
            static_cast<long long>(sample_ms), grmr_rejects, grmr_full_scans);
        if (stats_out) {
            stats_out[0] = prefill_ms;
            stats_out[1] = decode_ms;
            stats_out[2] = decode_count;
            stats_out[3] = generated;
            stats_out[4] = prefix_reused ? 1 : 0;
            stats_out[5] = sample_ms;
            stats_out[6] = grmr_rejects;
        }
        return result;
    }
};

// Thread-safe handle registry preventing UAF across concurrent generate()/cancel()/close().
std::mutex g_sessions_mu;
std::unordered_map<int64_t, std::shared_ptr<Session>> g_sessions;
std::atomic<int64_t> g_next_handle{1};

int64_t register_session(std::shared_ptr<Session> s) {
    const int64_t id = g_next_handle.fetch_add(1, std::memory_order_relaxed);
    std::lock_guard<std::mutex> lock(g_sessions_mu);
    g_sessions.emplace(id, std::move(s));
    return id;
}

std::shared_ptr<Session> lookup_session(int64_t id) {
    if (id <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_sessions_mu);
    auto it = g_sessions.find(id);
    return (it != g_sessions.end()) ? it->second : nullptr;
}

void close_session(int64_t id) {
    if (id <= 0) return;
    std::shared_ptr<Session> removed;
    {
        std::lock_guard<std::mutex> lock(g_sessions_mu);
        auto it = g_sessions.find(id);
        if (it != g_sessions.end()) {
            removed = std::move(it->second);
            g_sessions.erase(it);
        }
    }
    if (removed) {
        removed->cancelled.store(true, std::memory_order_release);
    }
    // `removed` drops here (or when any in-flight generate() finishes holding its shared_ptr).
}

void throw_illegal_state(JNIEnv * env, const char * msg) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) {
        env->ThrowNew(cls, msg ? msg : "Native llama.cpp error");
        env->DeleteLocalRef(cls);
    }
}

} // namespace

// === New LlmEngine / LlamaNative JNI entrypoints ===

extern "C" JNIEXPORT jlong JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeOpen(
    JNIEnv * env, jobject, jbyteArray path, jint nCtx, jboolean preferGpu, jboolean allowRepack
) {
    try {
        auto s = std::make_shared<Session>(
            utf8(env, path), static_cast<int>(nCtx), preferGpu == JNI_TRUE, allowRepack == JNI_TRUE);
        return static_cast<jlong>(register_session(std::move(s)));
    } catch (const std::exception & e) {
        throw_illegal_state(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_koma_reader_ml_LlamaNative_nativePreparePrefix(
    JNIEnv * env, jobject, jlong handle, jbyteArray prefix
) {
    auto s = lookup_session(static_cast<int64_t>(handle));
    if (!s) return JNI_FALSE;
    try {
        return s->prepare_prefix(utf8(env, prefix)) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception & e) {
        throw_illegal_state(env, e.what());
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeGenerate(
    JNIEnv * env, jobject,
    jlong handle,
    jobject thread,
    jbyteArray prompt,
    jbyteArray grammar,
    jfloat temp,
    jfloat minP,
    jfloat topP,
    jint topK,
    jfloat repeatPenalty,
    jint repeatLastN,
    jfloat presencePenalty,
    jfloat frequencyPenalty,
    jint seed,
    jint maxTokens,
    jlongArray statsOut,
    jobject progressCallback
) {
    auto s = lookup_session(static_cast<int64_t>(handle));
    if (!s) {
        throw_illegal_state(env, "Session handle is closed or invalid");
        return nullptr;
    }
    try {
        int64_t stats[7] = {0, 0, 0, 0, 0, 0, 0};
        const std::string result = s->generate(
            env, thread,
            utf8(env, prompt),
            utf8(env, grammar),
            static_cast<float>(temp),
            static_cast<float>(minP),
            static_cast<float>(topP),
            static_cast<int>(topK),
            static_cast<float>(repeatPenalty),
            static_cast<int>(repeatLastN),
            static_cast<float>(presencePenalty),
            static_cast<float>(frequencyPenalty),
            static_cast<int>(seed),
            static_cast<int>(maxTokens),
            stats,
            progressCallback
        );
        if (statsOut) {
            const jsize n = std::min<jsize>(env->GetArrayLength(statsOut), 7);
            jlong jstats[7] = {stats[0], stats[1], stats[2], stats[3], stats[4], stats[5], stats[6]};
            env->SetLongArrayRegion(statsOut, 0, n, jstats);
        }
        jbyteArray bytes = env->NewByteArray(static_cast<jsize>(result.size()));
        if (bytes && !result.empty()) {
            env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(result.size()), reinterpret_cast<const jbyte *>(result.data()));
        }
        return bytes;
    } catch (const std::exception & e) {
        throw_illegal_state(env, e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeCancel(JNIEnv *, jobject, jlong handle) {
    if (auto s = lookup_session(static_cast<int64_t>(handle))) {
        s->cancelled.store(true, std::memory_order_release);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeSetThreads(
    JNIEnv *, jobject, jlong handle, jint nThreads, jint nThreadsBatch
) {
    if (auto s = lookup_session(static_cast<int64_t>(handle))) {
        s->set_threads(static_cast<int>(nThreads), static_cast<int>(nThreadsBatch));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeSetTokenDelayMs(
    JNIEnv *, jobject, jlong handle, jint delayMs
) {
    if (auto s = lookup_session(static_cast<int64_t>(handle))) {
        s->set_token_delay_ms(static_cast<int>(delayMs));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeClose(JNIEnv *, jobject, jlong handle) {
    close_session(static_cast<int64_t>(handle));
}

extern "C" JNIEXPORT jint JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeActiveBackend(JNIEnv *, jobject, jlong handle) {
    if (auto s = lookup_session(static_cast<int64_t>(handle))) {
        return static_cast<jint>(s->active_backend);
    }
    return 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_koma_reader_ml_LlamaNative_nativeHasOpenCl(JNIEnv *, jobject) {
    return has_opencl_gpu_device() ? JNI_TRUE : JNI_FALSE;
}
