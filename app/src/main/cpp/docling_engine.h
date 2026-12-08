// Granite Docling V2 page converter on top of llama.cpp + mtmd.
// Plain C++ with no JNI, so the same file builds into the Android app and into the desktop test tool.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>

struct llama_model;
struct llama_context;
struct llama_sampler;
struct mtmd_context;

namespace gdv2 {

struct EngineConfig {
    std::string text_model_path;   // granite-docling-v2-*-text-*.gguf
    std::string mmproj_path;       // granite-docling-v2-*-mmproj-f16.gguf
    bool use_gpu = true;           // offload text and vision models to the first GPU device, if one is loaded
    int n_threads = 4;
    int n_ctx = 12288;             // image tokens + prompt + generated DocLang must fit
};

struct PageStats {
    int n_prompt_tokens = 0;       // text + image tokens evaluated before generation
    int n_image_tokens = 0;
    int n_generated = 0;
    double t_prompt_ms = 0;        // vision encoder + prefill
    double t_generate_ms = 0;
    bool truncated = false;        // stopped by max_tokens or the context limit, not by end-of-text
    bool cancelled = false;
};

// Called every few generated tokens. Return false to stop the page early.
using ProgressFn = std::function<bool(int n_generated)>;

class Engine {
public:
    Engine() = default;
    ~Engine();
    Engine(const Engine &) = delete;
    Engine & operator=(const Engine &) = delete;

    // Loads ggml backends built as dynamic libraries (GGML_BACKEND_DL). dir == nullptr searches the default paths.
    static void load_backends(const char * dir);
    // One line per ggml device, e.g. "CPU (CPU)" or "GPUOpenCL (QUALCOMM Adreno(TM) 830)".
    static std::string list_devices();

    bool load(const EngineConfig & cfg, std::string & err);
    void unload();
    bool loaded() const { return vctx_ != nullptr; }

    // rgb: tightly packed 8-bit RGB, width * height * 3 bytes, one rendered PDF page.
    // prompt: "<doclang>" for the full page (see the model card for task prompts).
    bool convert_page(const uint8_t * rgb, int width, int height, int max_tokens, const std::string & prompt,
                      std::string & out, PageStats & stats, std::string & err, const ProgressFn & progress);

    // Thread-safe. The running convert_page() stops at the next token.
    void request_cancel() { cancel_.store(true); }

private:
    llama_model * model_ = nullptr;
    llama_context * lctx_ = nullptr;
    llama_sampler * smpl_ = nullptr;
    mtmd_context * vctx_ = nullptr;
    EngineConfig cfg_;
    std::atomic<bool> cancel_{false};
};

}  // namespace gdv2
