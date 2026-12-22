#pragma once
#include "net.h"
#include "datareader.h"
#include "kaldi-native-fbank/csrc/feature-fbank.h"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <vector>

namespace voice {
struct Block { long offset; size_t length; };
#include "model.h"

// Only fixed numeric tensors from one verified file are consumed. No model-supplied
// structure, sizes, operators or executable code are interpreted.
class Weights : public ncnn::DataReader {
    std::unique_ptr<FILE, decltype(&fclose)> file;
    mutable size_t next = 0;
public:
    explicit Weights(const char *path) : file(fopen(path, "rb"), fclose) {
        if (!file || fseek(file.get(), 0, SEEK_END) || ftell(file.get()) != 26485264)
            throw std::runtime_error("model");
    }
    bool copy(Block part, void *dest) const {
        return !fseek(file.get(), part.offset, SEEK_SET) &&
               fread(dest, 1, part.length, file.get()) == part.length;
    }
    size_t read(void *dest, size_t size) const override {
        if (next >= std::size(weights)) return 0;
        Block part = weights[next++];
        if (part.length != size) return 0;
        if (part.offset == 0) memset(dest, 0, size);
        else if (!copy(part, dest)) return 0;
        return size;
    }
    bool done() const { return next == std::size(weights); }
};

inline knf::FbankOptions options() {
    knf::FbankOptions f;
    f.frame_opts.dither = 0;
    f.frame_opts.snip_edges = false;
    f.mel_opts.num_bins = 80;
    f.mel_opts.high_freq = -400;
    return f;
}

// One encoder, one thread, variable-length windows. Reuse space between live
// tensors instead of retaining a separate buffer for each size seen so far.
class Workspace final : public ncnn::Allocator {
    static constexpr size_t capacity = 32 * 1024 * 1024;
    struct Range { size_t start, end; };
    std::vector<Range> used;
    unsigned char *storage = static_cast<unsigned char *>(ncnn::fastMalloc(capacity));
public:
    Workspace() = default;
    Workspace(const Workspace &) = delete;
    Workspace &operator=(const Workspace &) = delete;
    ~Workspace() override { if (storage) ncnn::fastFree(storage); }
    void *fastMalloc(size_t size) override {
        if (storage && size <= capacity - NCNN_MALLOC_OVERREAD) {
            const size_t bytes = ncnn::alignSize(size + NCNN_MALLOC_OVERREAD, NCNN_MALLOC_ALIGN);
            size_t pos = 0;
            auto next = used.begin();
            while (next != used.end() && next->start - pos < bytes) {
                pos = next->end;
                ++next;
            }
            if (bytes <= capacity - pos) {
                used.insert(next, Range{pos, pos + bytes});
                return storage + pos;
            }
        }
        // Larger workspaces requested by other CPU kernels remain short-lived.
        return ncnn::fastMalloc(size);
    }
    void fastFree(void *p) override {
        for (auto it = used.begin(); it != used.end(); ++it) {
            if (storage + it->start == p) {
                used.erase(it);
                return;
            }
        }
        ncnn::fastFree(p);
    }
};

class Encoder {
    Workspace workspace;
    ncnn::Net net;
    const knf::FbankOptions opts = options();
    knf::FeatureWindowFunction window{opts.frame_opts};
    knf::FbankComputer fbank{opts};
    std::vector<float> projection;
    float bias[192];
public:
    explicit Encoder(const char *path) : projection(192 * 10240) {
        static_assert(projectionWeight.length == 192 * 10240 * sizeof(float));
        static_assert(projectionBias.length == sizeof(bias));
        Weights reader(path);
        net.opt.num_threads = 1;
        // The small Winograd transform avoids expanding all convolution weights
        // four to seven times. The same workspace serves inputs and scratch.
        net.opt.use_winograd63_convolution = false;
        net.opt.use_winograd43_convolution = false;
        net.opt.blob_allocator = &workspace;
        net.opt.workspace_allocator = &workspace;
        net.opt.use_fp16_storage = false;
        net.opt.use_fp16_arithmetic = false;
        net.opt.use_fp16_packed = false;
        const auto *params = reinterpret_cast<const unsigned char *>(graph);
        ncnn::DataReaderFromMemory graphReader(params);
        if (net.load_param(graphReader)) throw std::runtime_error("graph");
        if (net.load_model(reader)) throw std::runtime_error("load");
        if (!reader.done() ||
            !reader.copy(projectionWeight, projection.data()) || !reader.copy(projectionBias, bias))
            throw std::runtime_error("weights");
    }

    ncnn::Mat features(const std::vector<float>& audio) {
        const int frames = knf::NumFrames(audio.size(), opts.frame_opts);
        if (frames < 28 || frames > 240) throw std::runtime_error("duration");
        ncnn::Mat input(frames, 80, 1);
        if (input.empty()) throw std::bad_alloc();
        std::vector<float> signal;
        float sum[80] = {};
        for (int i = 0; i < frames; ++i) {
            signal.clear();
            knf::ExtractWindow(0, audio, i, opts.frame_opts, window, &signal);
            float row[80];
            fbank.Compute(0, 1, &signal, row);
            for (int j = 0; j < 80; ++j) {
                input.row(j)[i] = row[j];
                sum[j] += row[j];
            }
        }
        for (int j = 0; j < 80; ++j) {
            const float avg = sum[j] / frames;
            for (int i = 0; i < frames; ++i) input.row(j)[i] -= avg;
        }
        return input;
    }

    void embed(const ncnn::Mat& input, float *result) {
        auto ex = net.create_extractor();
        ncnn::Mat out;
        if (ex.input("v0", input) || ex.extract(outputName, out) ||
            out.c != 512 || out.h != 10 || out.w != (input.w + 7) / 8 || out.elemsize != 4)
            throw std::runtime_error("inference");
        // Pool time per (channel, mel bin), then project means and sample deviations.
        std::vector<float> stats(10240);
        for (int c = 0; c < 512; ++c) {
            const ncnn::Mat plane = out.channel(c);
            for (int h = 0; h < 10; ++h) {
                const float *row = plane.row(h);
                int p = c * 10 + h;
                float sum = 0, var = 0;
                for (int i = 0; i < out.w; ++i) sum += row[i];
                float mean = stats[p] = sum / out.w;
                for (int i = 0; i < out.w; ++i) var += (row[i]-mean) * (row[i]-mean);
                stats[5120 + p] = std::sqrt(var / (out.w - 1) + 1e-8f);
            }
        }
        for (int k = 0; k < 192; ++k) {
            const float *row = projection.data() + k * stats.size();
            float sum = 0;
            for (size_t j = 0; j < stats.size(); ++j) sum += row[j] * stats[j];
            result[k] = bias[k] + sum;
            if (!std::isfinite(result[k])) throw std::runtime_error("output");
        }
    }
};
}
