// Lite search's text encoder: a BERT-style encoder (paraphrase-multilingual-MiniLM-L12-v2, int8)
// run straight from its ONNX file, without ONNX Runtime. See minilm.cpp.
#pragma once

#include <cstdint>
#include <memory>
#include <string>

namespace minilm {

struct Model;
class ThreadPool;

class Encoder {
public:
    /** Reads [path] (the int8 ONNX file). Returns null and fills [error] if it can't. */
    static std::unique_ptr<Encoder> load(const char* path, int threads, std::string* error);
    ~Encoder();

    /** Width of an embedding (384). */
    int dim() const;

    /**
     * Mean over the [n] tokens' last hidden states, scaled to unit length, into [out] (dim()
     * floats). [ids] are the tokenizer's output, `<s>` and `</s>` included; every one counts.
     */
    void embed(const int32_t* ids, int n, float* out);

    /** Which matrix kernel runs: "dotprod", "neon" or "scalar". */
    const char* kernel() const;

private:
    Encoder() = default;
    std::unique_ptr<Model> model_;
    std::unique_ptr<ThreadPool> pool_;
};

}  // namespace minilm
