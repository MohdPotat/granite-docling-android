#include "docling_engine.h"

#include "ggml-backend.h"
#include "llama.h"
#include "mtmd-helper.h"
#include "mtmd.h"

#include <chrono>
#include <memory>
#include <vector>

namespace gdv2 {

namespace {

constexpr int kBatch = 2048;    // logical batch for prompt/image evaluation
constexpr int kUBatch = 512;    // physical batch

double now_ms() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

// DocLang tags and location values are special tokens, so they must be rendered (special = true).
std::string token_to_piece(const llama_vocab * vocab, llama_token tok) {
    char buf[128];
    const int n = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, true);
    if (n >= 0) {
        return std::string(buf, n);
    }
    std::string s(static_cast<size_t>(-n), '\0');
    llama_token_to_piece(vocab, tok, s.data(), -n, 0, true);
    return s;
}

// The model's chat template (chat_template.jinja on the model card), with the image placed before the prompt.
std::string build_prompt(const std::string & task) {
    return std::string("<|start_of_role|>user<|end_of_role|>") + mtmd_default_marker() + task +
           "<|end_of_text|>\n<|start_of_role|>assistant<|end_of_role|>";
}

}  // namespace

Engine::~Engine() { unload(); }

void Engine::load_backends(const char * dir) {
    if (dir != nullptr && dir[0] != '\0') {
        ggml_backend_load_all_from_path(dir);
    } else {
        ggml_backend_load_all();
    }
}

std::string Engine::list_devices() {
    std::string s;
    for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        const char * type = "?";
        switch (ggml_backend_dev_type(dev)) {
            case GGML_BACKEND_DEVICE_TYPE_CPU:   type = "CPU"; break;
            case GGML_BACKEND_DEVICE_TYPE_GPU:   type = "GPU"; break;
            case GGML_BACKEND_DEVICE_TYPE_IGPU:  type = "iGPU"; break;
            case GGML_BACKEND_DEVICE_TYPE_ACCEL: type = "ACCEL"; break;
            default: break;
        }
        s += std::string(ggml_backend_dev_name(dev)) + " [" + type + "] " + ggml_backend_dev_description(dev) + "\n";
    }
    return s;
}

bool Engine::load(const EngineConfig & cfg, std::string & err) {
    unload();
    cfg_ = cfg;
    llama_backend_init();

    llama_model_params mp = llama_model_default_params();
    static ggml_backend_dev_t no_devices[] = { nullptr };  // empty list: weights and compute stay on the CPU
    if (cfg.use_gpu) {
        mp.n_gpu_layers = 999;
    } else {
        mp.n_gpu_layers = 0;
        mp.devices = no_devices;
    }
    model_ = llama_model_load_from_file(cfg.text_model_path.c_str(), mp);
    if (model_ == nullptr) {
        err = "failed to load text model: " + cfg.text_model_path;
        return false;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = static_cast<uint32_t>(cfg.n_ctx);
    cp.n_batch = kBatch;
    cp.n_ubatch = kUBatch;
    cp.n_threads = cfg.n_threads;
    cp.n_threads_batch = cfg.n_threads;
    cp.offload_kqv = cfg.use_gpu;
    cp.op_offload = cfg.use_gpu;
    cp.no_perf = false;
    lctx_ = llama_init_from_model(model_, cp);
    if (lctx_ == nullptr) {
        err = "failed to create llama context (n_ctx " + std::to_string(cfg.n_ctx) + ")";
        unload();
        return false;
    }

    smpl_ = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl_, llama_sampler_init_greedy());  // the model card decodes greedily

    mtmd_context_params vp = mtmd_context_params_default();
    vp.use_gpu = cfg.use_gpu;
    vp.n_threads = cfg.n_threads;
    vp.print_timings = true;
    vctx_ = mtmd_init_from_file(cfg.mmproj_path.c_str(), model_, vp);
    if (vctx_ == nullptr) {
        err = "failed to load vision projector: " + cfg.mmproj_path;
        unload();
        return false;
    }
    if (!mtmd_support_vision(vctx_)) {
        err = "projector file has no vision encoder: " + cfg.mmproj_path;
        unload();
        return false;
    }
    return true;
}

void Engine::unload() {
    if (vctx_ != nullptr) { mtmd_free(vctx_); vctx_ = nullptr; }
    if (smpl_ != nullptr) { llama_sampler_free(smpl_); smpl_ = nullptr; }
    if (lctx_ != nullptr) { llama_free(lctx_); lctx_ = nullptr; }
    if (model_ != nullptr) { llama_model_free(model_); model_ = nullptr; }
}

bool Engine::convert_page(const uint8_t * rgb, int width, int height, int max_tokens, const std::string & prompt,
                          std::string & out, PageStats & stats, std::string & err, const ProgressFn & progress) {
    out.clear();
    stats = PageStats{};
    cancel_.store(false);
    if (!loaded()) {
        err = "engine not loaded";
        return false;
    }
    if (rgb == nullptr || width <= 0 || height <= 0) {
        err = "empty page image";
        return false;
    }

    // Every page starts from an empty KV cache: pages are independent requests.
    llama_memory_clear(llama_get_memory(lctx_), true);
    llama_sampler_reset(smpl_);

    std::unique_ptr<mtmd_bitmap, decltype(&mtmd_bitmap_free)> bmp(
        mtmd_bitmap_init(static_cast<uint32_t>(width), static_cast<uint32_t>(height), rgb), mtmd_bitmap_free);
    if (!bmp) {
        err = "mtmd_bitmap_init failed";
        return false;
    }

    const std::string text = build_prompt(prompt);
    mtmd_input_text input{ text.c_str(), text.size(), /* add_special */ true, /* parse_special */ true };
    std::unique_ptr<mtmd_input_chunks, decltype(&mtmd_input_chunks_free)> chunks(mtmd_input_chunks_init(),
                                                                                 mtmd_input_chunks_free);
    const mtmd_bitmap * bitmaps[1] = { bmp.get() };
    int32_t res = mtmd_tokenize(vctx_, chunks.get(), &input, bitmaps, 1);
    if (res != 0) {
        err = "mtmd_tokenize failed: " + std::to_string(res);
        return false;
    }

    stats.n_prompt_tokens = static_cast<int>(mtmd_helper_get_n_tokens(chunks.get()));
    for (size_t i = 0; i < mtmd_input_chunks_size(chunks.get()); ++i) {
        const mtmd_input_chunk * c = mtmd_input_chunks_get(chunks.get(), i);
        if (mtmd_input_chunk_get_type(c) == MTMD_INPUT_CHUNK_TYPE_IMAGE) {
            stats.n_image_tokens += static_cast<int>(mtmd_input_chunk_get_n_tokens(c));
        }
    }
    const int n_ctx = static_cast<int>(llama_n_ctx(lctx_));
    if (stats.n_prompt_tokens + 64 >= n_ctx) {
        err = "page needs " + std::to_string(stats.n_prompt_tokens) + " prompt tokens, context is " +
              std::to_string(n_ctx);
        return false;
    }

    const double t0 = now_ms();
    llama_pos n_past = 0;
    res = mtmd_helper_eval_chunks(vctx_, lctx_, chunks.get(), 0, 0, kBatch, true, &n_past);
    stats.t_prompt_ms = now_ms() - t0;
    if (res != 0) {
        err = "image/prompt evaluation failed: " + std::to_string(res);
        return false;
    }

    const llama_vocab * vocab = llama_model_get_vocab(model_);
    std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch(llama_batch_ext_init(lctx_),
                                                                            llama_batch_ext_free);
    const double t1 = now_ms();
    bool ended = false;
    for (int i = 0; i < max_tokens; ++i) {
        if (cancel_.load()) {
            stats.cancelled = true;
            break;
        }
        const llama_token tok = llama_sampler_sample(smpl_, lctx_, -1);
        if (llama_vocab_is_eog(vocab, tok)) {
            ended = true;
            break;
        }
        out += token_to_piece(vocab, tok);
        stats.n_generated++;

        if (n_past + 1 >= n_ctx) {
            break;  // context full: reported as truncated below
        }
        llama_batch_ext_clear(batch.get());
        const int32_t idx = llama_batch_ext_add_token(batch.get(), 0, tok);
        const llama_pos pos = n_past;
        if (idx < 0 || !llama_batch_ext_set_pos(batch.get(), idx, &pos) ||
            !llama_batch_ext_set_output_logits(batch.get(), idx, true)) {
            err = "failed to build decode batch";
            return false;
        }
        if (llama_process(lctx_, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            err = "decode failed at token " + std::to_string(stats.n_generated);
            return false;
        }
        n_past++;

        if (progress && stats.n_generated % 8 == 0 && !progress(stats.n_generated)) {
            stats.cancelled = true;
            break;
        }
    }
    stats.t_generate_ms = now_ms() - t1;
    stats.truncated = !ended && !stats.cancelled;
    return true;
}

}  // namespace gdv2
