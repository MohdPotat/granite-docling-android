// gdv2-convert: converts one page image to DocLang with the app's engine.
// usage: gdv2-convert --text T.gguf --mmproj M.gguf --image page.png [--cpu] [--threads N] [--max-tokens N] [--prompt P] [-o out.doclang]
#define STB_IMAGE_STATIC
#define STB_IMAGE_IMPLEMENTATION
#include "stb/stb_image.h"

#include "docling_engine.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>

int main(int argc, char ** argv) {
    gdv2::EngineConfig cfg;
    std::string image, out_path, prompt = "<doclang>";
    int max_tokens = 8192;
    for (int i = 1; i < argc; ++i) {
        std::string a = argv[i];
        auto next = [&]() -> std::string { if (i + 1 >= argc) { fprintf(stderr, "missing value for %s\n", a.c_str()); exit(2); } return argv[++i]; };
        if (a == "--text") cfg.text_model_path = next();
        else if (a == "--mmproj") cfg.mmproj_path = next();
        else if (a == "--image") image = next();
        else if (a == "--cpu") cfg.use_gpu = false;
        else if (a == "--threads") cfg.n_threads = std::atoi(next().c_str());
        else if (a == "--ctx") cfg.n_ctx = std::atoi(next().c_str());
        else if (a == "--max-tokens") max_tokens = std::atoi(next().c_str());
        else if (a == "--prompt") prompt = next();
        else if (a == "-o") out_path = next();
        else { fprintf(stderr, "unknown argument %s\n", a.c_str()); return 2; }
    }
    int w = 0, h = 0, c = 0;
    unsigned char * px = stbi_load(image.c_str(), &w, &h, &c, 3);
    if (!px) { fprintf(stderr, "cannot read %s\n", image.c_str()); return 1; }

    gdv2::Engine::load_backends(nullptr);
    fprintf(stderr, "devices:\n%s", gdv2::Engine::list_devices().c_str());
    gdv2::Engine engine;
    std::string err;
    if (!engine.load(cfg, err)) { fprintf(stderr, "load: %s\n", err.c_str()); return 1; }

    std::string doclang;
    gdv2::PageStats st;
    bool ok = engine.convert_page(px, w, h, max_tokens, prompt, doclang, st, err, nullptr);
    stbi_image_free(px);
    if (!ok) { fprintf(stderr, "convert: %s\n", err.c_str()); return 1; }

    fprintf(stderr, "image %dx%d | prompt tokens %d (image %d) | prompt %.0f ms | generated %d tokens in %.0f ms (%.1f tok/s) | truncated %d\n",
            w, h, st.n_prompt_tokens, st.n_image_tokens, st.t_prompt_ms, st.n_generated, st.t_generate_ms,
            st.n_generated * 1000.0 / (st.t_generate_ms > 0 ? st.t_generate_ms : 1), st.truncated ? 1 : 0);
    if (!out_path.empty()) { std::ofstream(out_path, std::ios::binary) << doclang; } else { fwrite(doclang.data(), 1, doclang.size(), stdout); }
    return 0;
}
