#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <array>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <fstream>
#include <limits>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sched.h>
#include <unistd.h>
#include <cstdlib>
#include <exception>
#include <mutex>
#include <new>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "llama.h"

#define LOG_TAG "SubNovaLlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

static std::atomic<uint64_t> g_init_cancel_gen{0};

static bool init_progress_cb(float /*progress*/, void * user_data) {
    if (!user_data) return true;
    const uint64_t my_gen = *static_cast<const uint64_t *>(user_data);
    return g_init_cancel_gen.load(std::memory_order_acquire) == my_gen;
}

uint64_t fnv1a_hash(const void * data, size_t len, uint64_t seed = 14695981039346656037ULL) {
    const auto * p = static_cast<const uint8_t *>(data);
    uint64_t h = seed;
    for (size_t i = 0; i < len; ++i) {
        h ^= p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

std::string make_syskv_path(const char * model_path, const std::string & sys_prefix,
                            uint32_t n_ctx, int type_k, int type_v,
                            int32_t max_seqs, bool kv_unified) {
    struct stat st{};
    uint64_t fsize = 0, fmtime = 0;
    if (stat(model_path, &st) == 0) {
        fsize  = static_cast<uint64_t>(st.st_size);
        fmtime = static_cast<uint64_t>(st.st_mtime);
    }
    uint64_t h = fnv1a_hash(sys_prefix.data(), sys_prefix.size());
    h = fnv1a_hash(&fsize, sizeof(fsize), h);
    h = fnv1a_hash(&fmtime, sizeof(fmtime), h);
    h = fnv1a_hash(&n_ctx, sizeof(n_ctx), h);
    h = fnv1a_hash(&type_k, sizeof(type_k), h);
    h = fnv1a_hash(&type_v, sizeof(type_v), h);
    h = fnv1a_hash(&max_seqs, sizeof(max_seqs), h);
    uint8_t unified_byte = kv_unified ? 1 : 0;
    h = fnv1a_hash(&unified_byte, sizeof(unified_byte), h);
    char suffix[40];
    std::snprintf(suffix, sizeof(suffix), ".v100_%016llx.syskv",
                  static_cast<unsigned long long>(h));
    return std::string(model_path) + suffix;
}

size_t utf8_complete_prefix_len(const std::string & s) {
    const size_t n = s.size();
    if (n == 0) return 0;
    size_t i = n;
    while (i > 0 && (n - i) < 4) {
        --i;
        uint8_t c = static_cast<uint8_t>(s[i]);
        if ((c & 0xC0) != 0x80) {
            size_t expected = 1;
            if      ((c & 0x80) == 0x00) expected = 1;
            else if ((c & 0xE0) == 0xC0) expected = 2;
            else if ((c & 0xF0) == 0xE0) expected = 3;
            else if ((c & 0xF8) == 0xF0) expected = 4;
            else return n;
            return (n - i >= expected) ? n : i;
        }
    }
    return n;
}

void utf8_to_utf16(const char * data, size_t len, std::vector<jchar> & out) {
    out.clear();
    if (out.capacity() < len) out.reserve(len);
    size_t i = 0;
    while (i < len) {
        uint8_t c = static_cast<uint8_t>(data[i]);
        uint32_t cp = 0xFFFD;
        if (c < 0x80) {
            cp = c;
            i += 1;
        } else if ((c & 0xE0) == 0xC0) {
            if (i + 1 < len) {
                uint8_t b1 = static_cast<uint8_t>(data[i + 1]);
                if ((b1 & 0xC0) == 0x80) {
                    uint32_t candidate = ((c & 0x1F) << 6) | (b1 & 0x3F);
                    if (candidate >= 0x80) {
                        cp = candidate;
                        i += 2;
                    } else {
                        i += 1;
                    }
                } else {
                    i += 1;
                }
            } else {
                i += 1;
            }
        } else if ((c & 0xF0) == 0xE0) {
            if (i + 2 < len) {
                uint8_t b1 = static_cast<uint8_t>(data[i + 1]);
                uint8_t b2 = static_cast<uint8_t>(data[i + 2]);
                if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80) {
                    uint32_t candidate = ((c & 0x0F) << 12) |
                                         ((b1 & 0x3F) << 6) |
                                         (b2 & 0x3F);
                    if (candidate >= 0x800 && !(candidate >= 0xD800 && candidate <= 0xDFFF)) {
                        cp = candidate;
                        i += 3;
                    } else {
                        i += 1;
                    }
                } else {
                    i += 1;
                }
            } else {
                i += 1;
            }
        } else if ((c & 0xF8) == 0xF0) {
            if (i + 3 < len) {
                uint8_t b1 = static_cast<uint8_t>(data[i + 1]);
                uint8_t b2 = static_cast<uint8_t>(data[i + 2]);
                uint8_t b3 = static_cast<uint8_t>(data[i + 3]);
                if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 && (b3 & 0xC0) == 0x80) {
                    uint32_t candidate = ((c & 0x07) << 18) |
                                         ((b1 & 0x3F) << 12) |
                                         ((b2 & 0x3F) << 6) |
                                         (b3 & 0x3F);
                    if (candidate >= 0x10000 && candidate <= 0x10FFFF) {
                        cp = candidate;
                        i += 4;
                    } else {
                        i += 1;
                    }
                } else {
                    i += 1;
                }
            } else {
                i += 1;
            }
        } else {
            i += 1;
        }

        if (cp <= 0xFFFF && !(cp >= 0xD800 && cp <= 0xDFFF)) {
            out.push_back(static_cast<jchar>(cp));
        } else if (cp >= 0x10000 && cp <= 0x10FFFF) {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 | (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 | (cp & 0x3FF)));
        } else {
            out.push_back(0xFFFD);
        }
    }
}

bool jbytearray_to_std_string(JNIEnv * env, jbyteArray arr, std::string & out) {
    out.clear();
    if (!env || !arr || env->ExceptionCheck()) return false;
    jsize len = env->GetArrayLength(arr);
    if (env->ExceptionCheck()) return false;
    if (len <= 0) return true;
    jbyte * bytes = env->GetByteArrayElements(arr, nullptr);
    if (!bytes || env->ExceptionCheck()) {
        if (bytes) env->ReleaseByteArrayElements(arr, bytes, JNI_ABORT);
        return false;
    }
    try {
        out.assign(reinterpret_cast<const char *>(bytes), static_cast<size_t>(len));
    } catch (...) {
        env->ReleaseByteArrayElements(arr, bytes, JNI_ABORT);
        throw;
    }
    env->ReleaseByteArrayElements(arr, bytes, JNI_ABORT);
    return !env->ExceptionCheck();
}

bool jstring_to_std_string(JNIEnv * env, jstring jstr, std::string & out) {
    out.clear();
    if (!env || !jstr || env->ExceptionCheck()) return false;
    const char * chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars || env->ExceptionCheck()) {
        if (chars) env->ReleaseStringUTFChars(jstr, chars);
        return false;
    }
    jsize len = env->GetStringUTFLength(jstr);
    try {
        out.assign(chars, static_cast<size_t>(len));
    } catch (...) {
        env->ReleaseStringUTFChars(jstr, chars);
        throw;
    }
    env->ReleaseStringUTFChars(jstr, chars);
    return !env->ExceptionCheck();
}

bool emit_utf8_chunk(JNIEnv * env, jobject callback, jmethodID on_token_mid,
                     const char * data, size_t len,
                     std::vector<jchar> & u16_scratch) {
    if (!callback || !on_token_mid || len == 0) return true;
    utf8_to_utf16(data, len, u16_scratch);
    if (u16_scratch.empty()) return true;
    jstring jpiece = env->NewString(u16_scratch.data(), static_cast<jsize>(u16_scratch.size()));
    if (!jpiece) return false;
    jboolean keep_going = env->CallBooleanMethod(callback, on_token_mid, jpiece);
    env->DeleteLocalRef(jpiece);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return keep_going == JNI_TRUE;
}

constexpr const char * kStopSeqs[] = { "<|im_end|>", "<|im_start|>", "<|endoftext|>" };

size_t find_earliest_stop_seq(const std::string & s, size_t start_pos) {
    size_t earliest = std::string::npos;
    for (const char * seq : kStopSeqs) {
        size_t pos = s.find(seq, start_pos);
        if (pos != std::string::npos && pos < earliest) {
            earliest = pos;
        }
    }
    return earliest;
}

size_t stop_seq_prefix_suffix_len(const std::string & s) {
    const size_t n = s.size();
    size_t max_hold = 0;
    for (const char * seq : kStopSeqs) {
        const size_t seq_len = std::strlen(seq);
        const size_t max_check = std::min(n, seq_len - 1);
        for (size_t len = max_check; len > max_hold; --len) {
            if (s.compare(n - len, len, seq, len) == 0) {
                max_hold = len;
                break;
            }
        }
    }
    return max_hold;
}

// Detect 1-gram repeated 8 times consecutively OR 2..6-gram repeated 4 times consecutively.
bool has_token_ngram_loop(const std::vector<llama_token> & toks) {
    const size_t n = toks.size();
    if (n >= 8) {
        const llama_token last = toks[n - 1];
        bool rep1 = true;
        for (size_t i = 2; i <= 8; ++i) {
            if (toks[n - i] != last) {
                rep1 = false;
                break;
            }
        }
        if (rep1) return true;
    }
    for (size_t k = 2; k <= 6; ++k) {
        if (n < k * 4) break;
        bool match = true;
        for (size_t r = 1; r < 4 && match; ++r) {
            for (size_t j = 0; j < k; ++j) {
                if (toks[n - k + j] != toks[n - (r + 1) * k + j]) {
                    match = false;
                    break;
                }
            }
        }
        if (match) return true;
    }
    return false;
}

struct LlamaEngine {
    llama_model       * model   = nullptr;
    llama_context     * ctx     = nullptr;
    const llama_vocab * vocab   = nullptr;
    llama_batch_ext   * batch   = nullptr;
    llama_sampler     * cached_smpl = nullptr;
    float cached_temp = -1.0f;
    float cached_top_p = -1.0f;
    float cached_freq_penalty = -1.0f;
    float cached_repeat_penalty = -1.0f;

    std::vector<llama_token> sys_tokens;
    std::vector<llama_token> kv_tokens;
    std::vector<llama_token> desired_scratch;
    std::string piece_buf;
    std::string full_utf8_scratch;
    std::string pending_utf8_scratch;
    std::vector<jchar> u16_scratch;
    std::vector<llama_token> turn_tokens_scratch;
    std::vector<llama_token> gen_tokens_scratch;
    std::vector<uint8_t> sys_kv_ram;
    std::array<llama_token, 4> stop_tokens{};
    size_t stop_token_count = 0;
    llama_token think_token = LLAMA_TOKEN_NULL;
    std::string loaded_model_path;

    int32_t n_batch = 512;
    int32_t max_seqs = 1;
    bool is_offline_mode = false;
    std::atomic<uint64_t> cancel_gen{0};
    std::atomic<uint64_t> active_req_gen{0};
    std::atomic<uint64_t> init_gen{0};
    std::mutex mu;
    cpu_set_t perf_mask{};
    bool use_perf_mask = false;

    struct ScopedPerfAffinity {
        bool active = false;
        bool has_prev = false;
        cpu_set_t prev{};
        explicit ScopedPerfAffinity(const LlamaEngine & eng) {
            if (eng.use_perf_mask) {
                has_prev = (sched_getaffinity(0, sizeof(prev), &prev) == 0);
                if (sched_setaffinity(0, sizeof(eng.perf_mask), &eng.perf_mask) == 0) {
                    active = true;
                }
            }
        }
        ~ScopedPerfAffinity() {
            if (active && has_prev) {
                sched_setaffinity(0, sizeof(prev), &prev);
            }
        }
    };

    struct ScopedActiveGen {
        std::atomic<uint64_t> & slot;
        ScopedActiveGen(std::atomic<uint64_t> & s, uint64_t gen) : slot(s) {
            slot.store(gen, std::memory_order_release);
        }
        ~ScopedActiveGen() {
            slot.store(0, std::memory_order_release);
        }
    };

    LlamaEngine() {
        desired_scratch.reserve(512);
        piece_buf.resize(64, '\0');
        full_utf8_scratch.reserve(256);
        pending_utf8_scratch.reserve(64);
        gen_tokens_scratch.reserve(256);
    }

    ~LlamaEngine() {
        if (cached_smpl) llama_sampler_free(cached_smpl);
        if (batch) llama_batch_ext_free(batch);
        if (ctx)   llama_free(ctx);
        if (model) llama_model_free(model);
    }

    void request_stop(uint64_t up_to_gen) {
        uint64_t cur = cancel_gen.load(std::memory_order_relaxed);
        while (cur < up_to_gen &&
               !cancel_gen.compare_exchange_weak(
                   cur, up_to_gen,
                   std::memory_order_release,
                   std::memory_order_relaxed)) {
        }
    }

    void reset_to_sys_kv(llama_memory_t mem) {
        llama_memory_clear(mem, false);
        if (!sys_kv_ram.empty() &&
            llama_state_seq_set_data(ctx, sys_kv_ram.data(), sys_kv_ram.size(), 0) > 0) {
            kv_tokens.assign(sys_tokens.begin(), sys_tokens.end());
        } else {
            kv_tokens.clear();
        }
    }

    bool is_stop_token(llama_token id) const {
        for (size_t i = 0; i < stop_token_count; ++i) {
            if (stop_tokens[i] == id) return true;
        }
        return false;
    }

    llama_sampler * build_sampler(float temp, float top_p, float freq_penalty, float repeat_penalty) const {
        const bool want_greedy = (temp <= 0.05f);
        const float eff_temp   = want_greedy ? 0.0f : temp;
        const float eff_top_p  = want_greedy ? 1.0f : top_p;
        const bool use_penalties = (freq_penalty > 0.0f || repeat_penalty > 1.0001f);

        llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
        sparams.no_perf = true;
        llama_sampler * smpl = llama_sampler_chain_init(sparams);

        if (think_token != LLAMA_TOKEN_NULL) {
            llama_logit_bias bias{ think_token, -INFINITY };
            llama_sampler_chain_add(smpl, llama_sampler_init_logit_bias(
                    llama_vocab_n_tokens(vocab), 1, &bias));
        }

        if (want_greedy) {
            if (use_penalties) {
                llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
                llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
                        llama_vocab_n_tokens(vocab), 64, repeat_penalty, freq_penalty, 0.0f));
            }
            llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
        } else {
            llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
            if (use_penalties) {
                llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
                        llama_vocab_n_tokens(vocab), 64, repeat_penalty, freq_penalty, 0.0f));
            }
            llama_sampler_chain_add(smpl, llama_sampler_init_top_p(eff_top_p, 1));
            llama_sampler_chain_add(smpl, llama_sampler_init_temp(eff_temp));
            llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
        }
        return smpl;
    }

    llama_sampler * get_or_build_sampler(float temp, float top_p, float freq_penalty, float repeat_penalty) {
        const bool want_greedy = (temp <= 0.05f);
        const float eff_temp   = want_greedy ? 0.0f : temp;
        const float eff_top_p  = want_greedy ? 1.0f : top_p;
        if (cached_smpl &&
            std::fabs(cached_temp - eff_temp) < 1e-4f &&
            std::fabs(cached_top_p - eff_top_p) < 1e-4f &&
            std::fabs(cached_freq_penalty - freq_penalty) < 1e-4f &&
            std::fabs(cached_repeat_penalty - repeat_penalty) < 1e-4f) {
            llama_sampler_reset(cached_smpl);
            return cached_smpl;
        }
        if (cached_smpl) {
            llama_sampler_free(cached_smpl);
            cached_smpl = nullptr;
        }
        cached_smpl = build_sampler(temp, top_p, freq_penalty, repeat_penalty);
        cached_temp = eff_temp;
        cached_top_p = eff_top_p;
        cached_freq_penalty = freq_penalty;
        cached_repeat_penalty = repeat_penalty;
        return cached_smpl;
    }

    bool tokenize_into(const std::string & text, bool add_special, bool parse_special,
                       std::vector<llama_token> & out) const {
        if (text.empty()) {
            out.clear();
            return false;
        }
        size_t guess = std::max<size_t>(out.capacity(), text.size() + 8);
        out.resize(guess);
        int32_t actual = llama_tokenize(
                vocab, text.data(), static_cast<int32_t>(text.size()),
                out.data(), static_cast<int32_t>(out.size()),
                add_special, parse_special);
        if (actual < 0) {
            int32_t needed = -actual;
            if (needed <= 0) {
                out.clear();
                return false;
            }
            out.resize(static_cast<size_t>(needed));
            actual = llama_tokenize(
                    vocab, text.data(), static_cast<int32_t>(text.size()),
                    out.data(), needed, add_special, parse_special);
            if (actual < 0) {
                out.clear();
                return false;
            }
        }
        out.resize(static_cast<size_t>(actual));
        return !out.empty();
    }

    bool eval_slice(const std::vector<llama_token> & tokens, size_t start_idx, bool need_last_logits, llama_seq_id seq_id = 0) {
        const size_t total = tokens.size();
        for (size_t offset = start_idx; offset < total; offset += static_cast<size_t>(n_batch)) {
            const size_t chunk = std::min(static_cast<size_t>(n_batch), total - offset);
            llama_batch_ext_clear(batch);
            for (size_t i = 0; i < chunk; ++i) {
                int32_t idx = llama_batch_ext_add_token(batch, seq_id, tokens[offset + i]);
                if (idx < 0) return false;
                llama_pos pos = static_cast<llama_pos>(offset + i);
                llama_batch_ext_set_pos(batch, idx, &pos);
                bool is_very_last = need_last_logits && (offset + i + 1 == total);
                llama_batch_ext_set_output_logits(batch, idx, is_very_last);
            }
            if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
                return false;
            }
        }
        return true;
    }

    static bool abort_cb(void * data) {
        auto * e = static_cast<LlamaEngine *>(data);
        if (!e) return false;
        uint64_t active = e->active_req_gen.load(std::memory_order_relaxed);
        if (active == 0) {
            return g_init_cancel_gen.load(std::memory_order_acquire) !=
                   e->init_gen.load(std::memory_order_relaxed);
        }
        return e->cancel_gen.load(std::memory_order_acquire) >= active;
    }

    bool build_context(int32_t n_threads, int32_t ctx_size, const std::string & system_prefix, bool is_offline, bool is_reconfigure) {
        if (!model || !vocab) return false;
        if (g_init_cancel_gen.load(std::memory_order_acquire) != init_gen.load(std::memory_order_relaxed)) {
            return false;
        }

        if (cached_smpl) {
            llama_sampler_free(cached_smpl);
            cached_smpl = nullptr;
        }
        cached_temp = -1.0f;
        cached_top_p = -1.0f;
        cached_freq_penalty = -1.0f;
        cached_repeat_penalty = -1.0f;
        if (batch) { llama_batch_ext_free(batch); batch = nullptr; }
        if (ctx)   { llama_free(ctx); ctx = nullptr; }
        sys_tokens.clear();
        kv_tokens.clear();
        sys_kv_ram.clear();

        is_offline_mode = is_offline;
        const bool is_live_hq = (!is_offline && ctx_size > 1024);
        const int32_t offline_threads = std::clamp(n_threads, 4, 6);
        const int32_t decode_threads = is_offline
                ? offline_threads
                : (is_live_hq ? std::clamp(n_threads, 2, 4) : std::clamp(n_threads, 2, 3));
        const int32_t prefill_threads = is_offline
                ? offline_threads
                : std::clamp(n_threads, 3, 4);
        max_seqs = is_offline ? 4 : 1;

        // Live mode: dynamically build a Performance-cluster CPU mask (excluding top-2 Prime cores on 2+6 SM8850)
        // so ggml worker threads stay inside one 12MB L2 cluster and never steal Prime cores from 120fps video/UI.
        // Offline mode: disable perf_mask so SM8850's 2 Prime + Perf cores are unlocked (4..6T avoids saturating all 8 cores).
        use_perf_mask = false;
        if (!is_offline) {
            long ncpus = sysconf(_SC_NPROCESSORS_CONF);
            if (ncpus >= 6 && ncpus <= 16) {
                std::vector<std::pair<long, int>> freqs;
                freqs.reserve(static_cast<size_t>(ncpus));
                for (int c = 0; c < static_cast<int>(ncpus); ++c) {
                    std::string fpath = "/sys/devices/system/cpu/cpu" + std::to_string(c) + "/cpufreq/cpuinfo_max_freq";
                    std::ifstream ifs(fpath);
                    long khz = 0;
                    if (ifs >> khz && khz > 0) {
                        freqs.emplace_back(khz, c);
                    }
                }
                if (static_cast<int>(freqs.size()) >= 6) {
                    long max_khz = 0;
                    for (const auto & p : freqs) {
                        if (p.first > max_khz) max_khz = p.first;
                    }
                    long min_perf_khz = (max_khz * 55) / 100;
                    CPU_ZERO(&perf_mask);
                    int perf_count = 0;
                    for (const auto & p : freqs) {
                        if (p.first < max_khz && p.first >= min_perf_khz) {
                            CPU_SET(p.second, &perf_mask);
                            ++perf_count;
                        }
                    }
                    if (perf_count >= prefill_threads) {
                        use_perf_mask = true;
                    }
                } else if (ncpus == 8 && prefill_threads <= 6) {
                    // Fallback when SELinux restricts cpufreq sysfs on 8-core SM8850 (cores 0..5 = Perf cluster)
                    CPU_ZERO(&perf_mask);
                    for (int c = 0; c < 6; ++c) CPU_SET(c, &perf_mask);
                    use_perf_mask = true;
                }
            }
        }

        const uint32_t actual_ctx = is_offline
                ? static_cast<uint32_t>(std::clamp(ctx_size, 2048, 6144))
                : static_cast<uint32_t>(std::clamp(ctx_size, 384, 2048));
        n_batch = static_cast<int32_t>(std::min<uint32_t>(512, actual_ctx));

        auto init_ctx_kv = [&](enum ggml_type kv_type, enum llama_flash_attn_type fa_type) -> llama_context * {
            llama_context_params cparams = llama_context_default_params();
            cparams.n_ctx           = actual_ctx;
            cparams.n_batch         = static_cast<uint32_t>(n_batch);
            cparams.n_ubatch        = static_cast<uint32_t>(n_batch);
            cparams.n_seq_max       = static_cast<uint32_t>(max_seqs);
            cparams.kv_unified      = (max_seqs > 1);
            cparams.n_threads       = decode_threads;
            cparams.n_threads_batch = prefill_threads;
            cparams.type_k          = kv_type;
            cparams.type_v          = kv_type;
            cparams.flash_attn_type = fa_type;
            cparams.no_perf         = true;
            cparams.op_offload      = false;
            return llama_init_from_model(model, cparams);
        };

        enum ggml_type active_kv = GGML_TYPE_Q8_0;
        ctx = init_ctx_kv(GGML_TYPE_Q8_0, LLAMA_FLASH_ATTN_TYPE_ENABLED);
        if (!ctx) {
            active_kv = GGML_TYPE_F16;
            ctx = init_ctx_kv(GGML_TYPE_F16, LLAMA_FLASH_ATTN_TYPE_AUTO);
        }
        if (!ctx) return false;
        llama_set_abort_callback(ctx, abort_cb, this);

        batch = llama_batch_ext_init(ctx);
        if (!batch) return false;

        kv_tokens.reserve(actual_ctx);
        desired_scratch.reserve(actual_ctx);
        turn_tokens_scratch.reserve(actual_ctx);
        u16_scratch.reserve(512);

        tokenize_into(system_prefix, true, true, sys_tokens);
        kv_tokens.clear();
        sys_kv_ram.clear();
        if (!sys_tokens.empty()) {
            std::string snap_path = make_syskv_path(
                    loaded_model_path.c_str(), system_prefix, actual_ctx,
                    static_cast<int>(active_kv), static_cast<int>(active_kv),
                    max_seqs, (max_seqs > 1));
            bool loaded_snap = false;
            if (access(snap_path.c_str(), R_OK) == 0) {
                std::vector<llama_token> disk_toks(sys_tokens.size());
                size_t n_loaded = 0;
                size_t nread = llama_state_seq_load_file(
                        ctx, snap_path.c_str(), 0,
                        disk_toks.data(), disk_toks.size(), &n_loaded);
                if (nread > 0 && n_loaded == sys_tokens.size() && disk_toks == sys_tokens) {
                    loaded_snap = true;
                    kv_tokens.assign(sys_tokens.begin(), sys_tokens.end());
                } else {
                    llama_memory_clear(llama_get_memory(ctx), false);
                }
            }
            if (!loaded_snap) {
                if (!eval_slice(sys_tokens, 0, false, 0)) return false;
                kv_tokens.assign(sys_tokens.begin(), sys_tokens.end());
                char tmp_suffix[64];
                std::snprintf(
                        tmp_suffix, sizeof(tmp_suffix), ".tmp.%lld.%zu",
                        static_cast<long long>(getpid()),
                        std::hash<std::thread::id>{}(std::this_thread::get_id()));
                std::string tmp_path = snap_path + tmp_suffix;
                if (llama_state_seq_save_file(ctx, tmp_path.c_str(), 0, sys_tokens.data(), sys_tokens.size()) > 0) {
                    if (std::rename(tmp_path.c_str(), snap_path.c_str()) != 0) {
                        unlink(tmp_path.c_str());
                    }
                } else {
                    unlink(tmp_path.c_str());
                }
            }
            size_t sz = llama_state_seq_get_size(ctx, 0);
            if (sz > 0 && sz <= 16u * 1024u * 1024u) {
                sys_kv_ram.resize(sz);
                if (llama_state_seq_get_data(ctx, sys_kv_ram.data(), sys_kv_ram.size(), 0) != sz) {
                    sys_kv_ram.clear();
                }
            }
        }

        LOGI("%s (CPU KleidiAI, offline=%d, perfMask=%d, decode=%dT, prefill=%dT, nCtx=%u, nSeqMax=%d, thinkTok=%d, KV=%s, sys=%zu tok)",
             is_reconfigure ? "SubNova v10.0 GGUF context reconfigured" : "SubNova v10.0 GGUF ready",
             is_offline ? 1 : 0, use_perf_mask ? 1 : 0, decode_threads, prefill_threads, actual_ctx, max_seqs,
             static_cast<int>(think_token), active_kv == GGML_TYPE_Q8_0 ? "Q8_0+FA" : "F16", sys_tokens.size());
        return true;
    }

    bool init(const char * model_path, int32_t n_threads, int32_t ctx_size, const std::string & system_prefix, bool is_offline) {
        static std::once_flag backend_flag;
        std::call_once(backend_flag, []() {
            llama_backend_init();
        });

        uint64_t my_gen = g_init_cancel_gen.load(std::memory_order_acquire);
        init_gen.store(my_gen, std::memory_order_release);

        if (cached_smpl) { llama_sampler_free(cached_smpl); cached_smpl = nullptr; }
        if (batch) { llama_batch_ext_free(batch); batch = nullptr; }
        if (ctx)   { llama_free(ctx); ctx = nullptr; }
        if (model) { llama_model_free(model); model = nullptr; }

        llama_model_params mparams = llama_model_default_params();
        mparams.load_mode                  = LLAMA_LOAD_MODE_MMAP;
        mparams.n_gpu_layers               = 0;
        mparams.use_extra_bufts            = true;
        mparams.progress_callback          = init_progress_cb;
        mparams.progress_callback_user_data = &my_gen;

        if (g_init_cancel_gen.load(std::memory_order_acquire) != my_gen) {
            LOGI("GGUF model load cancelled before start: %s", model_path);
            return false;
        }

        struct ScopedModelReadahead {
            int fd = -1;
            std::atomic<bool> stop{false};
            std::thread worker;

            ScopedModelReadahead(const char * path, uint64_t cancel_gen_snapshot) {
                if (!path || path[0] == '\0') return;
                fd = open(path, O_RDONLY | O_CLOEXEC);
                if (fd < 0) return;

                struct stat st{};
                if (fstat(fd, &st) != 0 || st.st_size <= 0) {
                    close(fd);
                    fd = -1;
                    return;
                }

#if defined(POSIX_FADV_SEQUENTIAL)
                posix_fadvise(fd, 0, 0, POSIX_FADV_SEQUENTIAL);
#endif

                const int64_t file_size = static_cast<int64_t>(st.st_size);
                const int worker_fd = fd;
                try {
                    worker = std::thread([this, worker_fd, file_size, cancel_gen_snapshot]() {
                        constexpr size_t kChunkBytes = 4u * 1024u * 1024u;
                        int64_t offset = 0;
                        while (offset < file_size &&
                               !stop.load(std::memory_order_relaxed) &&
                               g_init_cancel_gen.load(std::memory_order_acquire) == cancel_gen_snapshot) {
                            const size_t remaining = static_cast<size_t>(file_size - offset);
                            const size_t chunk_len = std::min(kChunkBytes, remaining);
                            if (readahead(worker_fd, static_cast<off64_t>(offset), chunk_len) == -1) {
                                if (errno == EINTR) continue;
                                break;
                            }
                            offset += static_cast<int64_t>(chunk_len);
                        }
                    });
                } catch (...) {
                    close(fd);
                    fd = -1;
                }
            }

            ~ScopedModelReadahead() {
                stop.store(true, std::memory_order_relaxed);
                if (worker.joinable()) {
                    worker.join();
                }
                if (fd >= 0) {
                    close(fd);
                    fd = -1;
                }
            }

            ScopedModelReadahead(const ScopedModelReadahead &) = delete;
            ScopedModelReadahead & operator=(const ScopedModelReadahead &) = delete;
        };

        errno = 0;
        int old_prio = getpriority(PRIO_PROCESS, 0);
        bool prio_ok = (errno == 0);
        setpriority(PRIO_PROCESS, 0, -8);
        {
            ScopedModelReadahead readahead_guard(model_path, my_gen);
            model = llama_model_load_from_file(model_path, mparams);
        }
        if (prio_ok) {
            setpriority(PRIO_PROCESS, 0, old_prio);
        }

        if (!model) {
            LOGE("Failed to load GGUF model (or cancelled): %s", model_path);
            return false;
        }
        if (g_init_cancel_gen.load(std::memory_order_acquire) != my_gen) {
            llama_model_free(model);
            model = nullptr;
            LOGI("GGUF model load cancelled after mmap: %s", model_path);
            return false;
        }

        vocab = llama_model_get_vocab(model);
        loaded_model_path = model_path;

        stop_token_count = 0;
        const char * kStops[] = { "<|im_end|>", "<|im_start|>", "<|endoftext|>" };
        for (const char * st : kStops) {
            llama_token tmp[2];
            int32_t nt = llama_tokenize(vocab, st, static_cast<int32_t>(std::strlen(st)), tmp, 2, false, true);
            if (nt == 1 && stop_token_count < stop_tokens.size()) {
                stop_tokens[stop_token_count++] = tmp[0];
            }
        }

        think_token = LLAMA_TOKEN_NULL;
        {
            const char * kThink = "<think>";
            llama_token tmp[4];
            int32_t nt = llama_tokenize(vocab, kThink, static_cast<int32_t>(std::strlen(kThink)), tmp, 4, false, true);
            if (nt == 1 && tmp[0] >= 0) {
                think_token = tmp[0];
            }
        }

        if (!build_context(n_threads, ctx_size, system_prefix, is_offline, false)) {
            LOGE("Failed to initialize GGUF context: %s", model_path);
            return false;
        }
        return true;
    }

    bool reconfigure_context(int32_t n_threads, int32_t ctx_size, const std::string & sys_prompt, bool is_offline) {
        const uint64_t my_gen = g_init_cancel_gen.load(std::memory_order_acquire);
        std::lock_guard<std::mutex> lock(mu);
        init_gen.store(my_gen, std::memory_order_release);
        if (!model || !vocab) return false;
        if (!build_context(n_threads, ctx_size, sys_prompt, is_offline, true)) {
            LOGE("Failed to reconfigure GGUF context: %s", loaded_model_path.c_str());
            return false;
        }
        return true;
    }

    void prefill_only(const std::string & prefix_prompt, uint64_t req_gen) {
        if (req_gen == 0 || cancel_gen.load(std::memory_order_acquire) >= req_gen) return;
        std::unique_lock<std::mutex> lock(mu, std::try_to_lock);
        if (!lock.owns_lock()) return;
        if (cancel_gen.load(std::memory_order_acquire) >= req_gen) return;
        if (!ctx || !batch) return;

        ScopedPerfAffinity aff(*this);
        ScopedActiveGen active_guard(active_req_gen, req_gen);

        if (!tokenize_into(prefix_prompt, false, true, turn_tokens_scratch)) return;

        const llama_pos n_ctx = static_cast<llama_pos>(llama_n_ctx_seq(ctx));
        desired_scratch.clear();
        desired_scratch.insert(desired_scratch.end(), sys_tokens.begin(), sys_tokens.end());
        desired_scratch.insert(desired_scratch.end(), turn_tokens_scratch.begin(), turn_tokens_scratch.end());
        if (static_cast<llama_pos>(desired_scratch.size()) >= n_ctx - 8) {
            LOGI("Prefill prompt exceeds n_ctx (%d): %zu tokens (skipping to preserve ChatML role tags)",
                 static_cast<int>(n_ctx), desired_scratch.size());
            return;
        }

        size_t lcp = 0;
        const size_t max_lcp = std::min(kv_tokens.size(), desired_scratch.size());
        while (lcp < max_lcp && kv_tokens[lcp] == desired_scratch[lcp]) {
            ++lcp;
        }
        if (lcp == desired_scratch.size()) return;

        llama_memory_t mem = llama_get_memory(ctx);
        if (lcp < kv_tokens.size()) {
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1)) {
                llama_memory_clear(mem, false);
                lcp = 0;
            }
        }

        if (eval_slice(desired_scratch, lcp, false, 0)) {
            kv_tokens = desired_scratch;
        } else {
            reset_to_sys_kv(mem);
        }
    }

    std::string generate_turn(
            JNIEnv * env,
            jobject callback,
            jmethodID on_token_mid,
            const std::string & turn_prompt,
            int32_t max_new_tokens,
            float temp,
            float top_p,
            float freq_penalty,
            float repeat_penalty,
            uint64_t req_gen) {
        if (req_gen == 0 || cancel_gen.load(std::memory_order_acquire) >= req_gen) return "";
        std::lock_guard<std::mutex> lock(mu);
        if (cancel_gen.load(std::memory_order_acquire) >= req_gen) return "";
        if (!ctx || !batch) return "";

        ScopedPerfAffinity aff(*this);
        ScopedActiveGen active_guard(active_req_gen, req_gen);

        if (!tokenize_into(turn_prompt, false, true, turn_tokens_scratch)) return "";

        const llama_pos n_ctx = static_cast<llama_pos>(llama_n_ctx_seq(ctx));
        desired_scratch.clear();
        desired_scratch.insert(desired_scratch.end(), sys_tokens.begin(), sys_tokens.end());
        desired_scratch.insert(desired_scratch.end(), turn_tokens_scratch.begin(), turn_tokens_scratch.end());
        if (desired_scratch.empty() || static_cast<llama_pos>(desired_scratch.size()) >= n_ctx - 8) {
            LOGE("Prompt exceeds n_ctx (%d): %zu tokens (refusing to slice ChatML role tags)",
                 static_cast<int>(n_ctx), desired_scratch.size());
            return "";
        }

        size_t lcp = 0;
        const size_t max_lcp = std::min(kv_tokens.size(), desired_scratch.size() - 1);
        while (lcp < max_lcp && kv_tokens[lcp] == desired_scratch[lcp]) {
            ++lcp;
        }

        llama_memory_t mem = llama_get_memory(ctx);
        if (lcp < kv_tokens.size()) {
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1)) {
                llama_memory_clear(mem, false);
                lcp = 0;
            }
        }

        if (!eval_slice(desired_scratch, lcp, true, 0)) {
            reset_to_sys_kv(mem);
            return "";
        }
        kv_tokens = desired_scratch;

        llama_sampler * smpl = get_or_build_sampler(temp, top_p, freq_penalty, repeat_penalty);

        llama_pos cur_pos = static_cast<llama_pos>(desired_scratch.size());
        full_utf8_scratch.clear();
        pending_utf8_scratch.clear();
        gen_tokens_scratch.clear();
        size_t emitted_len = 0;
        int batched_tokens = 0;
        bool aborted = false;
        const bool is_offline_batch = (callback == nullptr);

        for (int32_t step = 0; step < max_new_tokens && cur_pos < n_ctx; ++step) {
            if (cancel_gen.load(std::memory_order_acquire) >= req_gen) {
                aborted = true;
                break;
            }

            llama_token id = llama_sampler_sample(smpl, ctx, -1);
            if (llama_vocab_is_eog(vocab, id) || is_stop_token(id)) break;

            gen_tokens_scratch.push_back(id);
            if (is_offline_batch && has_token_ngram_loop(gen_tokens_scratch)) {
                aborted = true;
                break;
            }

            int32_t n = llama_token_to_piece(
                    vocab, id, piece_buf.data(),
                    static_cast<int32_t>(piece_buf.size()), 0, true);
            if (n < 0) {
                piece_buf.resize(static_cast<size_t>(-n));
                n = llama_token_to_piece(
                        vocab, id, piece_buf.data(),
                        static_cast<int32_t>(piece_buf.size()), 0, true);
            }
            if (n > 0) {
                pending_utf8_scratch.append(piece_buf.data(), static_cast<size_t>(n));
                size_t valid_len = utf8_complete_prefix_len(pending_utf8_scratch);
                if (valid_len > 0) {
                    full_utf8_scratch.append(pending_utf8_scratch.data(), valid_len);
                    pending_utf8_scratch.erase(0, valid_len);

                    size_t stop_pos = find_earliest_stop_seq(full_utf8_scratch, emitted_len);
                    if (stop_pos != std::string::npos) {
                        full_utf8_scratch.resize(stop_pos);
                        if (callback && stop_pos > emitted_len) {
                            emit_utf8_chunk(
                                    env, callback, on_token_mid,
                                    full_utf8_scratch.data() + emitted_len,
                                    stop_pos - emitted_len, u16_scratch);
                            emitted_len = stop_pos;
                        }
                        pending_utf8_scratch.clear();
                        break;
                    }

                    if (callback) {
                        // Hold back only the minimal trailing suffix that matches a proper prefix of any stop sequence
                        size_t hold_len = stop_seq_prefix_suffix_len(full_utf8_scratch);
                        size_t safe_end = (full_utf8_scratch.size() > hold_len)
                                ? (full_utf8_scratch.size() - hold_len)
                                : 0;
                        ++batched_tokens;

                        // Batch 3 tokens per JNI crossing (1st safe chunk flushed immediately for instant TTFT!)
                        if ((emitted_len == 0 || batched_tokens >= 3) && safe_end > emitted_len) {
                            bool keep_going = emit_utf8_chunk(
                                    env, callback, on_token_mid,
                                    full_utf8_scratch.data() + emitted_len,
                                    safe_end - emitted_len, u16_scratch);
                            emitted_len = safe_end;
                            batched_tokens = 0;
                            if (!keep_going) { aborted = true; break; }
                        }
                    }
                }
            }

            if (step + 1 >= max_new_tokens || cur_pos + 1 >= n_ctx) break;
            llama_batch_ext_clear(batch);
            int32_t idx = llama_batch_ext_add_token(batch, 0, id);
            if (idx < 0) { aborted = true; break; }
            llama_batch_ext_set_pos(batch, idx, &cur_pos);
            llama_batch_ext_set_output_logits(batch, idx, true);
            if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
                reset_to_sys_kv(mem);
                aborted = true;
                break;
            }
            kv_tokens.push_back(id);
            ++cur_pos;
        }

        if (!aborted && cancel_gen.load(std::memory_order_acquire) < req_gen) {
            if (!pending_utf8_scratch.empty()) {
                size_t valid_len = utf8_complete_prefix_len(pending_utf8_scratch);
                if (valid_len > 0) {
                    full_utf8_scratch.append(pending_utf8_scratch.data(), valid_len);
                    size_t stop_pos = find_earliest_stop_seq(full_utf8_scratch, emitted_len);
                    if (stop_pos != std::string::npos) {
                        full_utf8_scratch.resize(stop_pos);
                    }
                }
                pending_utf8_scratch.clear();
            }
            if (callback && full_utf8_scratch.size() > emitted_len) {
                emit_utf8_chunk(
                        env, callback, on_token_mid,
                        full_utf8_scratch.data() + emitted_len,
                        full_utf8_scratch.size() - emitted_len, u16_scratch);
                emitted_len = full_utf8_scratch.size();
            }
        } else {
            pending_utf8_scratch.clear();
        }

        return full_utf8_scratch;
    }

    std::vector<std::string> translate_parallel_batches(
            const std::vector<std::string> & prompts,
            int32_t max_new_tokens,
            float temp,
            float top_p,
            float freq_penalty,
            float repeat_penalty,
            uint64_t req_gen) {
        std::vector<std::string> results(prompts.size());
        if (prompts.empty() || req_gen == 0 || cancel_gen.load(std::memory_order_acquire) >= req_gen) {
            return results;
        }
        std::lock_guard<std::mutex> lock(mu);
        if (cancel_gen.load(std::memory_order_acquire) >= req_gen) return results;
        if (!ctx || !batch) return results;

        ScopedPerfAffinity aff(*this);
        ScopedActiveGen active_guard(active_req_gen, req_gen);

        std::vector<std::vector<llama_token>> all_tokens(prompts.size());
        std::vector<llama_token> tmp_turn;
        for (size_t i = 0; i < prompts.size(); ++i) {
            if (tokenize_into(prompts[i], false, true, tmp_turn)) {
                all_tokens[i].reserve(sys_tokens.size() + tmp_turn.size());
                all_tokens[i].insert(all_tokens[i].end(), sys_tokens.begin(), sys_tokens.end());
                all_tokens[i].insert(all_tokens[i].end(), tmp_turn.begin(), tmp_turn.end());
            }
        }

        // Compute longest common prefix across all non-empty prompts (sys_tokens + fixed batch instruction)
        size_t prefix_len = 0;
        bool has_any = false;
        size_t first_non_empty = 0;
        for (size_t i = 0; i < all_tokens.size(); ++i) {
            if (!all_tokens[i].empty()) {
                if (!has_any) {
                    has_any = true;
                    first_non_empty = i;
                    prefix_len = all_tokens[i].size();
                } else {
                    size_t common = 0;
                    const size_t lim = std::min(prefix_len, all_tokens[i].size());
                    while (common < lim && all_tokens[first_non_empty][common] == all_tokens[i][common]) {
                        ++common;
                    }
                    prefix_len = common;
                }
            }
        }
        if (!has_any) return results;

        // Ensure at least 1 suffix token remains for every non-empty prompt so logits are produced
        for (size_t i = 0; i < all_tokens.size(); ++i) {
            if (!all_tokens[i].empty() && all_tokens[i].size() <= prefix_len) {
                prefix_len = all_tokens[i].size() - 1;
            }
        }

        const llama_pos n_ctx = static_cast<llama_pos>(llama_n_ctx_seq(ctx));
        if (static_cast<llama_pos>(prefix_len) >= n_ctx - 16) {
            LOGE("Parallel batch shared prefix exceeds n_ctx (%d): %zu tokens",
                 static_cast<int>(n_ctx), prefix_len);
            return results;
        }

        // Prefill shared prefix once into seq_id = 0 (reusing existing KV cache on LCP match)
        std::vector<llama_token> prefix_tokens(
                all_tokens[first_non_empty].begin(),
                all_tokens[first_non_empty].begin() + static_cast<std::ptrdiff_t>(prefix_len));

        size_t lcp = 0;
        const size_t max_lcp = std::min(kv_tokens.size(), prefix_tokens.size());
        while (lcp < max_lcp && kv_tokens[lcp] == prefix_tokens[lcp]) {
            ++lcp;
        }

        llama_memory_t mem = llama_get_memory(ctx);
        for (int32_t s = 1; s < max_seqs; ++s) {
            llama_memory_seq_rm(mem, s, 0, -1);
        }
        if (lcp < kv_tokens.size()) {
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1)) {
                llama_memory_clear(mem, false);
                lcp = 0;
            }
        }
        if (lcp < prefix_tokens.size()) {
            if (!eval_slice(prefix_tokens, lcp, false, 0)) {
                reset_to_sys_kv(mem);
                return results;
            }
        }
        kv_tokens = prefix_tokens;

        const int32_t n_slots = std::min<int32_t>(max_seqs, static_cast<int32_t>(all_tokens.size()));
        for (int32_t s = 1; s < n_slots; ++s) {
            llama_memory_seq_cp(mem, 0, s, 0, -1);
        }

        struct SeqSlot {
            bool active = false;
            size_t prompt_idx = 0;
            size_t prefill_offset = 0;
            bool prefill_done = false;
            bool has_next_token = false;
            llama_token next_token = 0;
            llama_pos cur_pos = 0;
            int32_t gen_steps = 0;
            int32_t last_batch_idx = -1;
            llama_sampler * smpl = nullptr;
            std::vector<llama_token> gen_tokens;
            std::string out_utf8;
            std::string pending_utf8;
        };

        std::vector<SeqSlot> slots(static_cast<size_t>(n_slots));
        for (int32_t s = 0; s < n_slots; ++s) {
            slots[static_cast<size_t>(s)].smpl = build_sampler(temp, top_p, freq_penalty, repeat_penalty);
            slots[static_cast<size_t>(s)].gen_tokens.reserve(static_cast<size_t>(std::max(64, max_new_tokens)));
        }

        const int64_t total_kv_cap = static_cast<int64_t>(llama_n_ctx(ctx));
        auto current_kv_occupancy = [&]() -> int64_t {
            int64_t used = static_cast<int64_t>(prefix_len);
            for (int32_t i = 0; i < n_slots; ++i) {
                const SeqSlot & sl = slots[static_cast<size_t>(i)];
                if (sl.active && sl.cur_pos > static_cast<llama_pos>(prefix_len)) {
                    used += static_cast<int64_t>(sl.cur_pos) - static_cast<int64_t>(prefix_len);
                }
            }
            return used;
        };

        size_t next_prompt = 0;
        auto try_assign_slot = [&](int32_t s) {
            SeqSlot & slot = slots[static_cast<size_t>(s)];
            if (slot.active) return;
            while (next_prompt < all_tokens.size()) {
                const auto & toks = all_tokens[next_prompt];
                if (toks.size() <= prefix_len ||
                    static_cast<llama_pos>(toks.size()) >= n_ctx - 8 ||
                    static_cast<int64_t>(toks.size()) >= total_kv_cap - 8) {
                    ++next_prompt;
                    continue;
                }
                int32_t active_count = 0;
                int64_t committed_kv = static_cast<int64_t>(prefix_len);
                for (int32_t i = 0; i < n_slots; ++i) {
                    const SeqSlot & other = slots[static_cast<size_t>(i)];
                    if (!other.active) continue;
                    ++active_count;
                    const int64_t other_len = std::max<int64_t>(
                            static_cast<int64_t>(other.cur_pos),
                            static_cast<int64_t>(all_tokens[other.prompt_idx].size()));
                    committed_kv += std::max<int64_t>(0, other_len - static_cast<int64_t>(prefix_len));
                }
                const int64_t new_suffix = static_cast<int64_t>(toks.size() - prefix_len);
                const int64_t headroom = static_cast<int64_t>(active_count + 1) * 64;
                if (active_count > 0 && committed_kv + new_suffix + headroom > total_kv_cap) {
                    // Defer assigning new slot until an active slot finishes and frees unified KV pool cells
                    return;
                }
                size_t p_idx = next_prompt++;
                slot.active = true;
                slot.prompt_idx = p_idx;
                slot.prefill_offset = prefix_len;
                slot.prefill_done = false;
                slot.has_next_token = false;
                slot.next_token = 0;
                slot.cur_pos = static_cast<llama_pos>(prefix_len);
                slot.gen_steps = 0;
                slot.last_batch_idx = -1;
                slot.gen_tokens.clear();
                slot.out_utf8.clear();
                slot.pending_utf8.clear();
                if (slot.smpl) llama_sampler_reset(slot.smpl);
                return;
            }
            slot.active = false;
        };

        auto finish_slot = [&](int32_t s, bool discard_pending, bool assign_next) {
            SeqSlot & slot = slots[static_cast<size_t>(s)];
            if (!slot.active) return;
            if (!discard_pending && !slot.pending_utf8.empty()) {
                size_t valid_len = utf8_complete_prefix_len(slot.pending_utf8);
                if (valid_len > 0) {
                    slot.out_utf8.append(slot.pending_utf8.data(), valid_len);
                    size_t stop_pos = find_earliest_stop_seq(slot.out_utf8, 0);
                    if (stop_pos != std::string::npos) {
                        slot.out_utf8.resize(stop_pos);
                    }
                }
            }
            slot.pending_utf8.clear();
            results[slot.prompt_idx] = std::move(slot.out_utf8);
            slot.active = false;
            if (!llama_memory_seq_rm(mem, s, static_cast<llama_pos>(prefix_len), -1)) {
                llama_memory_seq_rm(mem, s, -1, -1);
                if (s != 0) {
                    llama_memory_seq_cp(mem, 0, s, 0, static_cast<llama_pos>(prefix_len));
                } else if (n_slots > 1) {
                    llama_memory_seq_cp(mem, 1, 0, 0, static_cast<llama_pos>(prefix_len));
                } else {
                    eval_slice(prefix_tokens, 0, false, 0);
                }
            }
            if (assign_next) {
                try_assign_slot(s);
            }
        };

        for (int32_t s = 0; s < n_slots; ++s) {
            try_assign_slot(s);
        }

        bool decode_failed = false;
        while (true) {
            if (cancel_gen.load(std::memory_order_acquire) >= req_gen) {
                for (int32_t s = 0; s < n_slots; ++s) {
                    finish_slot(s, true, false);
                }
                break;
            }

            // 1. Sample for every active slot that received logits in the previous step
            for (int32_t s = 0; s < n_slots; ++s) {
                SeqSlot & slot = slots[static_cast<size_t>(s)];
                if (!slot.active || slot.last_batch_idx < 0) continue;

                llama_token id = llama_sampler_sample(slot.smpl, ctx, slot.last_batch_idx);
                slot.last_batch_idx = -1;

                if (llama_vocab_is_eog(vocab, id) || is_stop_token(id)) {
                    finish_slot(s, false, true);
                    continue;
                }

                slot.gen_tokens.push_back(id);
                if (has_token_ngram_loop(slot.gen_tokens)) {
                    finish_slot(s, true, true);
                    continue;
                }

                int32_t n = llama_token_to_piece(
                        vocab, id, piece_buf.data(),
                        static_cast<int32_t>(piece_buf.size()), 0, true);
                if (n < 0) {
                    piece_buf.resize(static_cast<size_t>(-n));
                    n = llama_token_to_piece(
                            vocab, id, piece_buf.data(),
                            static_cast<int32_t>(piece_buf.size()), 0, true);
                }
                if (n > 0) {
                    slot.pending_utf8.append(piece_buf.data(), static_cast<size_t>(n));
                    size_t valid_len = utf8_complete_prefix_len(slot.pending_utf8);
                    if (valid_len > 0) {
                        slot.out_utf8.append(slot.pending_utf8.data(), valid_len);
                        slot.pending_utf8.erase(0, valid_len);
                        size_t stop_pos = find_earliest_stop_seq(slot.out_utf8, 0);
                        if (stop_pos != std::string::npos) {
                            slot.out_utf8.resize(stop_pos);
                            slot.pending_utf8.clear();
                            finish_slot(s, false, true);
                            continue;
                        }
                    }
                }

                ++slot.gen_steps;
                if (slot.gen_steps >= max_new_tokens || slot.cur_pos + 1 >= n_ctx) {
                    finish_slot(s, false, true);
                    continue;
                }

                slot.next_token = id;
                slot.has_next_token = true;
            }

            // Fill any deferred idle slots now that finished slots may have freed unified KV pool cells
            for (int32_t s = 0; s < n_slots && next_prompt < all_tokens.size(); ++s) {
                if (!slots[static_cast<size_t>(s)].active) {
                    try_assign_slot(s);
                }
            }

            // 2. Guard unified KV pool capacity before packing active decode & prefill tokens
            while (true) {
                int32_t ready_decodes = 0;
                for (int32_t s = 0; s < n_slots; ++s) {
                    const SeqSlot & sl = slots[static_cast<size_t>(s)];
                    if (sl.active && sl.prefill_done && sl.has_next_token) ++ready_decodes;
                }
                if (current_kv_occupancy() + ready_decodes <= total_kv_cap) break;

                int32_t victim = -1;
                llama_pos max_pos = -1;
                for (int32_t s = 0; s < n_slots; ++s) {
                    const SeqSlot & sl = slots[static_cast<size_t>(s)];
                    if (sl.active && sl.cur_pos > max_pos) {
                        max_pos = sl.cur_pos;
                        victim = s;
                    }
                }
                if (victim < 0) break;
                finish_slot(victim, false, false);
            }

            int64_t live_kv_used = current_kv_occupancy();
            llama_batch_ext_clear(batch);
            int32_t batch_count = 0;

            for (int32_t s = 0; s < n_slots; ++s) {
                SeqSlot & slot = slots[static_cast<size_t>(s)];
                if (!slot.active || !slot.prefill_done || !slot.has_next_token) continue;
                if (batch_count >= n_batch || live_kv_used + 1 > total_kv_cap) break;

                int32_t idx = llama_batch_ext_add_token(batch, s, slot.next_token);
                if (idx < 0) { decode_failed = true; break; }
                llama_batch_ext_set_pos(batch, idx, &slot.cur_pos);
                llama_batch_ext_set_output_logits(batch, idx, true);
                slot.last_batch_idx = idx;
                slot.has_next_token = false;
                ++slot.cur_pos;
                ++live_kv_used;
                ++batch_count;
            }
            if (decode_failed) break;

            int32_t prefill_slots = 0;
            for (int32_t s = 0; s < n_slots; ++s) {
                const SeqSlot & slot = slots[static_cast<size_t>(s)];
                if (slot.active && !slot.prefill_done) ++prefill_slots;
            }
            const int64_t kv_room = total_kv_cap - live_kv_used;
            if (prefill_slots > 0 && batch_count < n_batch && kv_room > 0) {
                const int32_t max_prefill = static_cast<int32_t>(
                        std::min<int64_t>(static_cast<int64_t>(n_batch - batch_count), kv_room));
                const int32_t share = std::max<int32_t>(1, max_prefill / prefill_slots);
                int32_t prefill_added = 0;
                for (int32_t s = 0; s < n_slots && batch_count < n_batch && prefill_added < max_prefill; ++s) {
                    SeqSlot & slot = slots[static_cast<size_t>(s)];
                    if (!slot.active || slot.prefill_done) continue;
                    const auto & toks = all_tokens[slot.prompt_idx];
                    const size_t avail = toks.size() - slot.prefill_offset;
                    const int32_t rem_budget = std::min(n_batch - batch_count, max_prefill - prefill_added);
                    const size_t cap = static_cast<size_t>(std::min(share, rem_budget));
                    const size_t take = std::min(avail, cap);
                    for (size_t k = 0; k < take; ++k) {
                        int32_t idx = llama_batch_ext_add_token(batch, s, toks[slot.prefill_offset + k]);
                        if (idx < 0) { decode_failed = true; break; }
                        llama_batch_ext_set_pos(batch, idx, &slot.cur_pos);
                        const bool is_last = (slot.prefill_offset + k + 1 == toks.size());
                        llama_batch_ext_set_output_logits(batch, idx, is_last);
                        if (is_last) {
                            slot.last_batch_idx = idx;
                            slot.prefill_done = true;
                        }
                        ++slot.cur_pos;
                        ++live_kv_used;
                        ++prefill_added;
                        ++batch_count;
                    }
                    if (decode_failed) break;
                    slot.prefill_offset += take;
                }
            }
            if (decode_failed) break;
            if (batch_count == 0) {
                bool assigned_any = false;
                for (int32_t s = 0; s < n_slots && next_prompt < all_tokens.size(); ++s) {
                    if (!slots[static_cast<size_t>(s)].active) {
                        try_assign_slot(s);
                        if (slots[static_cast<size_t>(s)].active) assigned_any = true;
                    }
                }
                if (assigned_any) continue;
                break;
            }

            if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
                decode_failed = true;
                break;
            }
        }

        if (decode_failed) {
            for (int32_t s = 0; s < n_slots; ++s) {
                finish_slot(s, true, false);
            }
            reset_to_sys_kv(mem);
        } else {
            for (int32_t s = 1; s < n_slots; ++s) {
                llama_memory_seq_rm(mem, s, 0, -1);
            }
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(prefix_len), -1)) {
                reset_to_sys_kv(mem);
            } else {
                kv_tokens = prefix_tokens;
            }
        }

        for (int32_t s = 0; s < n_slots; ++s) {
            if (slots[static_cast<size_t>(s)].smpl) {
                llama_sampler_free(slots[static_cast<size_t>(s)].smpl);
            }
        }
        return results;
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativeInit(
        JNIEnv * env, jobject /*thiz*/, jbyteArray jModelPath, jint nThreads, jint nCtx, jbyteArray jSysPrompt, jboolean isOffline) {
    LlamaEngine * engine = nullptr;
    try {
        if (!env || env->ExceptionCheck() || !jModelPath || !jSysPrompt) return 0L;
        std::string model_path;
        std::string sys_str;
        if (!jbytearray_to_std_string(env, jModelPath, model_path) || model_path.empty()) return 0L;
        if (!jbytearray_to_std_string(env, jSysPrompt, sys_str)) return 0L;

        engine = new (std::nothrow) LlamaEngine();
        if (!engine) {
            LOGE("OOM allocating LlamaEngine in nativeInit");
            return 0L;
        }

        bool ok = engine->init(
                model_path.c_str(),
                static_cast<int32_t>(nThreads),
                static_cast<int32_t>(nCtx),
                sys_str,
                isOffline == JNI_TRUE);
        if (!ok) {
            delete engine;
            return 0L;
        }
        return reinterpret_cast<jlong>(engine);
    } catch (const std::exception& e) {
        LOGE("JNI exception in nativeInit: %s", e.what());
        delete engine;
        return 0L;
    } catch (...) {
        LOGE("Unknown JNI exception in nativeInit");
        delete engine;
        return 0L;
    }
}

JNIEXPORT void JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativeCancelInit(
        JNIEnv * /*env*/, jobject /*thiz*/) {
    g_init_cancel_gen.fetch_add(1, std::memory_order_acq_rel);
}

JNIEXPORT void JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativePrefetchModel(
        JNIEnv * env, jclass /*clazz*/, jstring jPath) {
    try {
        if (!env || env->ExceptionCheck() || !jPath) return;
        std::string model_path;
        if (!jstring_to_std_string(env, jPath, model_path) || model_path.empty()) return;

        int fd = open(model_path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) return;

        struct stat st{};
        if (fstat(fd, &st) == 0 && st.st_size > 0) {
#if defined(POSIX_FADV_WILLNEED)
            posix_fadvise(fd, 0, st.st_size, POSIX_FADV_WILLNEED);
#endif
        }
        close(fd);
    } catch (const std::exception & e) {
        LOGE("JNI exception in nativePrefetchModel: %s", e.what());
    } catch (...) {
        LOGE("Unknown JNI exception in nativePrefetchModel");
    }
}

JNIEXPORT jboolean JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativeReconfigureContext(
        JNIEnv * env, jobject /*thiz*/,
        jlong ptr, jint nThreads, jint ctxSize, jstring sysPrompt, jboolean isOffline) {
    try {
        if (!env || env->ExceptionCheck() || ptr == 0L || !sysPrompt) return JNI_FALSE;
        std::string sys_str;
        if (!jstring_to_std_string(env, sysPrompt, sys_str)) return JNI_FALSE;
        auto * engine = reinterpret_cast<LlamaEngine *>(ptr);
        bool ok = engine->reconfigure_context(
                static_cast<int32_t>(nThreads),
                static_cast<int32_t>(ctxSize),
                sys_str,
                isOffline == JNI_TRUE);
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception & e) {
        LOGE("JNI exception in nativeReconfigureContext: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        LOGE("Unknown JNI exception in nativeReconfigureContext");
        return JNI_FALSE;
    }
}

JNIEXPORT jstring JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativeTranslateStream(
        JNIEnv * env, jobject /*thiz*/,
        jlong ptr,
        jbyteArray jTurnPrompt,
        jint maxTokens,
        jfloat temp,
        jfloat topP,
        jfloat freqPenalty,
        jfloat repeatPenalty,
        jlong reqGen,
        jobject callback) {
    try {
        if (!env || env->ExceptionCheck()) return nullptr;
        if (ptr == 0L || !jTurnPrompt) return env->NewStringUTF("");
        auto * engine = reinterpret_cast<LlamaEngine *>(ptr);

        std::string turn_prompt;
        if (!jbytearray_to_std_string(env, jTurnPrompt, turn_prompt)) {
            return env->ExceptionCheck() ? nullptr : env->NewStringUTF("");
        }

        jmethodID on_token_mid = nullptr;
        if (callback != nullptr) {
            jclass cls = env->GetObjectClass(callback);
            if (cls != nullptr) {
                on_token_mid = env->GetMethodID(cls, "onToken", "(Ljava/lang/String;)Z");
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    on_token_mid = nullptr;
                }
                env->DeleteLocalRef(cls);
            }
        }

        std::string out = engine->generate_turn(
                env, callback, on_token_mid, turn_prompt,
                static_cast<int32_t>(maxTokens),
                static_cast<float>(temp),
                static_cast<float>(topP),
                static_cast<float>(freqPenalty),
                static_cast<float>(repeatPenalty),
                static_cast<uint64_t>(reqGen));

        if (env->ExceptionCheck()) {
            return nullptr;
        }
        std::vector<jchar> u16;
        utf8_to_utf16(out.data(), out.size(), u16);
        return u16.empty()
                ? env->NewStringUTF("")
                : env->NewString(u16.data(), static_cast<jsize>(u16.size()));
    } catch (const std::exception& e) {
        LOGE("JNI exception in nativeTranslateStream: %s", e.what());
        return (env && !env->ExceptionCheck()) ? env->NewStringUTF("") : nullptr;
    } catch (...) {
        LOGE("Unknown JNI exception in nativeTranslateStream");
        return (env && !env->ExceptionCheck()) ? env->NewStringUTF("") : nullptr;
    }
}

JNIEXPORT jobjectArray JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativeTranslateParallelBatches(
        JNIEnv * env, jobject /*thiz*/,
        jlong ptr,
        jobjectArray jBatchPrompts,
        jint maxTokens,
        jfloat temp,
        jfloat topP,
        jfloat freqPenalty,
        jfloat repeatPenalty,
        jlong reqGen) {
    try {
        if (!env || env->ExceptionCheck()) return nullptr;
        jclass str_cls = env->FindClass("java/lang/String");
        if (!str_cls) return nullptr;

        if (ptr == 0L || !jBatchPrompts) {
            jobjectArray empty = env->NewObjectArray(0, str_cls, env->NewStringUTF(""));
            env->DeleteLocalRef(str_cls);
            return empty;
        }
        jsize count = env->GetArrayLength(jBatchPrompts);
        if (count <= 0) {
            jobjectArray empty = env->NewObjectArray(0, str_cls, env->NewStringUTF(""));
            env->DeleteLocalRef(str_cls);
            return empty;
        }

        std::vector<std::string> prompts(static_cast<size_t>(count));
        for (jsize i = 0; i < count; ++i) {
            auto jba = static_cast<jbyteArray>(env->GetObjectArrayElement(jBatchPrompts, i));
            if (jba) {
                jbytearray_to_std_string(env, jba, prompts[static_cast<size_t>(i)]);
                env->DeleteLocalRef(jba);
            }
            if (env->ExceptionCheck()) {
                env->DeleteLocalRef(str_cls);
                return nullptr;
            }
        }

        auto * engine = reinterpret_cast<LlamaEngine *>(ptr);
        std::vector<std::string> outs = engine->translate_parallel_batches(
                prompts,
                static_cast<int32_t>(maxTokens),
                static_cast<float>(temp),
                static_cast<float>(topP),
                static_cast<float>(freqPenalty),
                static_cast<float>(repeatPenalty),
                static_cast<uint64_t>(reqGen));

        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(str_cls);
            return nullptr;
        }

        jstring empty_str = env->NewStringUTF("");
        jobjectArray ret = env->NewObjectArray(count, str_cls, empty_str);
        env->DeleteLocalRef(empty_str);
        env->DeleteLocalRef(str_cls);
        if (!ret) return nullptr;

        std::vector<jchar> u16;
        for (jsize i = 0; i < count; ++i) {
            const std::string & s = outs[static_cast<size_t>(i)];
            if (!s.empty()) {
                utf8_to_utf16(s.data(), s.size(), u16);
                if (!u16.empty()) {
                    jstring js = env->NewString(u16.data(), static_cast<jsize>(u16.size()));
                    if (js) {
                        env->SetObjectArrayElement(ret, i, js);
                        env->DeleteLocalRef(js);
                    }
                }
            }
        }
        return ret;
    } catch (const std::exception& e) {
        LOGE("JNI exception in nativeTranslateParallelBatches: %s", e.what());
        return nullptr;
    } catch (...) {
        LOGE("Unknown JNI exception in nativeTranslateParallelBatches");
        return nullptr;
    }
}

JNIEXPORT void JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativePrefillOnly(
        JNIEnv * env, jobject /*thiz*/, jlong ptr, jbyteArray jPrefixPrompt, jlong reqGen) {
    try {
        if (!env || env->ExceptionCheck() || ptr == 0L || !jPrefixPrompt) return;
        auto * engine = reinterpret_cast<LlamaEngine *>(ptr);
        std::string prefix_prompt;
        if (!jbytearray_to_std_string(env, jPrefixPrompt, prefix_prompt)) return;
        engine->prefill_only(prefix_prompt, static_cast<uint64_t>(reqGen));
    } catch (const std::exception& e) {
        LOGE("JNI exception in nativePrefillOnly: %s", e.what());
    } catch (...) {
        LOGE("Unknown JNI exception in nativePrefillOnly");
    }
}

JNIEXPORT void JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativeStop(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong ptr, jlong cancelUpToGen) {
    try {
        if (ptr == 0L) return;
        auto * engine = reinterpret_cast<LlamaEngine *>(ptr);
        engine->request_stop(static_cast<uint64_t>(cancelUpToGen));
    } catch (const std::exception& e) {
        LOGE("JNI exception in nativeStop: %s", e.what());
    } catch (...) {
        LOGE("Unknown JNI exception in nativeStop");
    }
}

JNIEXPORT void JNICALL
Java_com_subnova_app_ai_NativeLlamaTranslator_nativeRelease(JNIEnv * /*env*/, jobject /*thiz*/, jlong ptr) {
    try {
        if (ptr == 0L) return;
        auto * engine = reinterpret_cast<LlamaEngine *>(ptr);
        engine->request_stop(std::numeric_limits<uint64_t>::max());
        {
            std::lock_guard<std::mutex> lock(engine->mu);
        }
        delete engine;
    } catch (const std::exception& e) {
        LOGE("JNI exception in nativeRelease: %s", e.what());
    } catch (...) {
        LOGE("Unknown JNI exception in nativeRelease");
    }
}

} // extern "C"
