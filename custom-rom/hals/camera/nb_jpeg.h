/*
 * Minimal zero-dependency Baseline JPEG encoder (YCbCr 4:2:0) for NV21 frames.
 * Used by nestbox-camera to populate HAL_PIXEL_FORMAT_BLOB still capture buffers.
 */
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace nestbox::cam {

namespace detail {

constexpr uint8_t kZigZag[64] = {
     0,  1,  5,  6, 14, 15, 27, 28,
     2,  4,  7, 13, 16, 26, 29, 42,
     3,  8, 12, 17, 25, 30, 41, 43,
     9, 11, 18, 24, 31, 40, 44, 53,
    10, 19, 23, 32, 39, 45, 52, 54,
    20, 22, 33, 38, 46, 51, 55, 60,
    21, 34, 37, 47, 50, 56, 59, 61,
    35, 36, 48, 49, 57, 58, 62, 63,
};

// Standard ITU-T T.81 Annex K quantization tables (natural order, reordered by kZigZag when emitting)
constexpr uint8_t kStdLumQt[64] = {
    16, 11, 10, 16,  24,  40,  51,  61,
    12, 12, 14, 19,  26,  58,  60,  55,
    14, 13, 16, 24,  40,  57,  69,  56,
    14, 17, 22, 29,  51,  87,  80,  62,
    18, 22, 37, 56,  68, 109, 103,  77,
    24, 35, 55, 64,  81, 104, 113,  92,
    49, 64, 78, 87, 103, 121, 120, 101,
    72, 92, 95, 98, 112, 100, 103,  99,
};

constexpr uint8_t kStdChrQt[64] = {
    17, 18, 24, 47, 99, 99, 99, 99,
    18, 21, 26, 66, 99, 99, 99, 99,
    24, 26, 56, 99, 99, 99, 99, 99,
    47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
};

constexpr uint8_t kDcLumBits[16] = {0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0};
constexpr uint8_t kDcLumVals[12] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};

constexpr uint8_t kDcChrBits[16] = {0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0};
constexpr uint8_t kDcChrVals[12] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};

constexpr uint8_t kAcLumBits[16] = {0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d};
constexpr uint8_t kAcLumVals[162] = {
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
};

constexpr uint8_t kAcChrBits[16] = {0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77};
constexpr uint8_t kAcChrVals[162] = {
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
};

struct HuffCode {
    uint16_t code = 0;
    uint8_t len = 0;
};

struct HuffTables {
    HuffCode dc_lum[16]{};
    HuffCode dc_chr[16]{};
    HuffCode ac_lum[256]{};
    HuffCode ac_chr[256]{};
    float cos_tbl[8][8]{};
    bool ready = false;
};

inline void build_huff(const uint8_t bits[16], const uint8_t* vals, HuffCode* out) {
    uint16_t code = 0;
    size_t idx = 0;
    for (int len = 1; len <= 16; ++len) {
        const int count = bits[len - 1];
        for (int i = 0; i < count; ++i) {
            const uint8_t sym = vals[idx++];
            out[sym].code = code;
            out[sym].len = static_cast<uint8_t>(len);
            ++code;
        }
        code <<= 1;
    }
}

inline const HuffTables& tables() {
    static const HuffTables t = [] {
        HuffTables tbl;
        build_huff(kDcLumBits, kDcLumVals, tbl.dc_lum);
        build_huff(kDcChrBits, kDcChrVals, tbl.dc_chr);
        build_huff(kAcLumBits, kAcLumVals, tbl.ac_lum);
        build_huff(kAcChrBits, kAcChrVals, tbl.ac_chr);
        constexpr double kPi = 3.14159265358979323846;
        for (int u = 0; u < 8; ++u) {
            const double cu = (u == 0) ? (1.0 / std::sqrt(2.0)) : 1.0;
            for (int x = 0; x < 8; ++x) {
                tbl.cos_tbl[u][x] = static_cast<float>(0.5 * cu * std::cos(((2.0 * x + 1.0) * u * kPi) / 16.0));
            }
        }
        tbl.ready = true;
        return tbl;
    }();
    return t;
}

class BitWriter {
public:
    explicit BitWriter(std::vector<uint8_t>& buf) : buf_(buf) {}

    void put_bits(uint32_t bits, int count) {
        acc_ = (acc_ << count) | (bits & ((1u << count) - 1u));
        nbits_ += count;
        while (nbits_ >= 8) {
            nbits_ -= 8;
            const uint8_t b = static_cast<uint8_t>((acc_ >> nbits_) & 0xFFu);
            buf_.push_back(b);
            if (b == 0xFF) buf_.push_back(0x00);
        }
    }

    void flush() {
        if (nbits_ > 0) {
            put_bits((1u << (8 - nbits_)) - 1u, 8 - nbits_);
        }
    }

private:
    std::vector<uint8_t>& buf_;
    uint32_t acc_ = 0;
    int nbits_ = 0;
};

inline int bit_category(int val) {
    int v = val < 0 ? -val : val;
    int bits = 0;
    while (v > 0) {
        ++bits;
        v >>= 1;
    }
    return bits;
}

inline void emit_vlc(BitWriter& bw, int val, const HuffCode& hc) {
    const int cat = bit_category(val);
    // Note: caller looks up table using cat/run; this writes bits for nonzero val.
    (void)hc;
    const uint32_t mag = (val < 0) ? static_cast<uint32_t>(val + (1 << cat) - 1) : static_cast<uint32_t>(val);
    bw.put_bits(mag, cat);
}

inline void encode_block(const float block[64], const float inv_qt[64],
                         const HuffCode dc_tbl[16], const HuffCode ac_tbl[256],
                         const HuffTables& tbl, int& prev_dc, BitWriter& bw) {
    // Separable 2D FDCT: tmp = C * block, coeff = tmp * C^T
    float tmp[64];
    for (int r = 0; r < 8; ++r) {
        for (int u = 0; u < 8; ++u) {
            float s = 0.0f;
            for (int c = 0; c < 8; ++c) {
                s += block[r * 8 + c] * tbl.cos_tbl[u][c];
            }
            tmp[r * 8 + u] = s;
        }
    }

    int q[64];
    for (int v = 0; v < 8; ++v) {
        for (int u = 0; u < 8; ++u) {
            float s = 0.0f;
            for (int r = 0; r < 8; ++r) {
                s += tbl.cos_tbl[v][r] * tmp[r * 8 + u];
            }
            const int nat = v * 8 + u;
            const int zz = kZigZag[nat];
            const float val = s * inv_qt[nat];
            q[zz] = static_cast<int>(val >= 0.0f ? (val + 0.5f) : (val - 0.5f));
        }
    }

    // DC coefficient
    const int diff = q[0] - prev_dc;
    prev_dc = q[0];
    const int dc_cat = bit_category(diff);
    bw.put_bits(dc_tbl[dc_cat].code, dc_tbl[dc_cat].len);
    if (dc_cat > 0) emit_vlc(bw, diff, dc_tbl[dc_cat]);

    // AC coefficients
    int last_nz = 63;
    while (last_nz > 0 && q[last_nz] == 0) --last_nz;
    int zero_run = 0;
    for (int i = 1; i <= last_nz; ++i) {
        if (q[i] == 0) {
            ++zero_run;
            if (zero_run == 16) {
                bw.put_bits(ac_tbl[0xF0].code, ac_tbl[0xF0].len);
                zero_run = 0;
            }
            continue;
        }
        const int cat = bit_category(q[i]);
        const uint8_t sym = static_cast<uint8_t>((zero_run << 4) | cat);
        bw.put_bits(ac_tbl[sym].code, ac_tbl[sym].len);
        emit_vlc(bw, q[i], ac_tbl[sym]);
        zero_run = 0;
    }
    if (last_nz < 63) {
        bw.put_bits(ac_tbl[0x00].code, ac_tbl[0x00].len);
    }
}

inline void write_be16(std::vector<uint8_t>& out, uint16_t v) {
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(v & 0xFF));
}

inline void write_dht(std::vector<uint8_t>& out, uint8_t tc_th, const uint8_t bits[16], const uint8_t* vals, size_t nvals) {
    write_be16(out, 0xFFC4);
    write_be16(out, static_cast<uint16_t>(2 + 1 + 16 + nvals));
    out.push_back(tc_th);
    out.insert(out.end(), bits, bits + 16);
    out.insert(out.end(), vals, vals + nvals);
}

} // namespace detail

inline bool encode_nv21_to_jpeg(const uint8_t* nv21, int fw, int fh,
                                int w, int h, int quality,
                                std::vector<uint8_t>& out) {
    if (!nv21 || fw <= 0 || fh <= 0 || w <= 0 || h <= 0) return false;
    const int q_clamped = std::max(1, std::min(100, quality));
    const int scale = (q_clamped < 50) ? (5000 / q_clamped) : (200 - q_clamped * 2);

    uint8_t lum_qt[64]{};
    uint8_t chr_qt[64]{};
    float inv_lum[64]{};
    float inv_chr[64]{};
    for (int i = 0; i < 64; ++i) {
        int lq = (detail::kStdLumQt[i] * scale + 50) / 100;
        int cq = (detail::kStdChrQt[i] * scale + 50) / 100;
        lq = std::max(1, std::min(255, lq));
        cq = std::max(1, std::min(255, cq));
        lum_qt[i] = static_cast<uint8_t>(lq);
        chr_qt[i] = static_cast<uint8_t>(cq);
        inv_lum[i] = 1.0f / static_cast<float>(lq);
        inv_chr[i] = 1.0f / static_cast<float>(cq);
    }

    const auto& tbl = detail::tables();
    out.clear();
    out.reserve(static_cast<size_t>(w) * h / 4);

    // SOI
    detail::write_be16(out, 0xFFD8);

    // APP0 (JFIF 1.01)
    static constexpr uint8_t kApp0[] = {
        0xFF, 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F', 0x00,
        0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
    };
    out.insert(out.end(), kApp0, kApp0 + sizeof(kApp0));

    // DQT (table 0 = lum, table 1 = chr; stored in zigzag order per JFIF)
    uint8_t zz_lum[64]{};
    uint8_t zz_chr[64]{};
    for (int i = 0; i < 64; ++i) {
        zz_lum[detail::kZigZag[i]] = lum_qt[i];
        zz_chr[detail::kZigZag[i]] = chr_qt[i];
    }
    detail::write_be16(out, 0xFFDB);
    detail::write_be16(out, 2 + 1 + 64);
    out.push_back(0x00);
    out.insert(out.end(), zz_lum, zz_lum + 64);
    detail::write_be16(out, 0xFFDB);
    detail::write_be16(out, 2 + 1 + 64);
    out.push_back(0x01);
    out.insert(out.end(), zz_chr, zz_chr + 64);

    // SOF0 (Baseline DCT, YCbCr 4:2:0)
    detail::write_be16(out, 0xFFC0);
    detail::write_be16(out, 17);
    out.push_back(8);
    detail::write_be16(out, static_cast<uint16_t>(h));
    detail::write_be16(out, static_cast<uint16_t>(w));
    out.push_back(3);
    out.push_back(1); out.push_back(0x22); out.push_back(0); // Y: 2x2, qt 0
    out.push_back(2); out.push_back(0x11); out.push_back(1); // Cb: 1x1, qt 1
    out.push_back(3); out.push_back(0x11); out.push_back(1); // Cr: 1x1, qt 1

    // DHT
    detail::write_dht(out, 0x00, detail::kDcLumBits, detail::kDcLumVals, sizeof(detail::kDcLumVals));
    detail::write_dht(out, 0x10, detail::kAcLumBits, detail::kAcLumVals, sizeof(detail::kAcLumVals));
    detail::write_dht(out, 0x01, detail::kDcChrBits, detail::kDcChrVals, sizeof(detail::kDcChrVals));
    detail::write_dht(out, 0x11, detail::kAcChrBits, detail::kAcChrVals, sizeof(detail::kAcChrVals));

    // SOS
    detail::write_be16(out, 0xFFDA);
    detail::write_be16(out, 12);
    out.push_back(3);
    out.push_back(1); out.push_back(0x00);
    out.push_back(2); out.push_back(0x11);
    out.push_back(3); out.push_back(0x11);
    out.push_back(0); out.push_back(63); out.push_back(0);

    const uint8_t* src_y = nv21;
    const uint8_t* src_vu = nv21 + static_cast<size_t>(fw) * fh;

    detail::BitWriter bw(out);
    int prev_dc_y = 0, prev_dc_cb = 0, prev_dc_cr = 0;

    for (int mcu_y = 0; mcu_y < h; mcu_y += 16) {
        for (int mcu_x = 0; mcu_x < w; mcu_x += 16) {
            // 4 Y 8x8 blocks: (0,0), (8,0), (0,8), (8,8)
            for (int by = 0; by < 16; by += 8) {
                for (int bx = 0; bx < 16; bx += 8) {
                    float blk[64];
                    for (int r = 0; r < 8; ++r) {
                        const int py = std::min(mcu_y + by + r, h - 1);
                        const int sy = (py * fh) / h;
                        const uint8_t* row = src_y + sy * fw;
                        for (int c = 0; c < 8; ++c) {
                            const int px = std::min(mcu_x + bx + c, w - 1);
                            const int sx = (px * fw) / w;
                            blk[r * 8 + c] = static_cast<float>(row[sx]) - 128.0f;
                        }
                    }
                    detail::encode_block(blk, inv_lum, tbl.dc_lum, tbl.ac_lum, tbl, prev_dc_y, bw);
                }
            }

            // 1 Cb and 1 Cr 8x8 block (2x2 subsampled)
            float cb_blk[64];
            float cr_blk[64];
            for (int r = 0; r < 8; ++r) {
                const int py = std::min(mcu_y + r * 2, h - 1);
                const int sy_uv = std::min((py * fh) / h / 2, (fh / 2) - 1);
                const uint8_t* uv_row = src_vu + static_cast<size_t>(sy_uv) * (fw / 2) * 2;
                for (int c = 0; c < 8; ++c) {
                    const int px = std::min(mcu_x + c * 2, w - 1);
                    const int sx_uv = std::min((px * fw) / w / 2, (fw / 2) - 1);
                    cr_blk[r * 8 + c] = static_cast<float>(uv_row[sx_uv * 2]) - 128.0f;
                    cb_blk[r * 8 + c] = static_cast<float>(uv_row[sx_uv * 2 + 1]) - 128.0f;
                }
            }
            detail::encode_block(cb_blk, inv_chr, tbl.dc_chr, tbl.ac_chr, tbl, prev_dc_cb, bw);
            detail::encode_block(cr_blk, inv_chr, tbl.dc_chr, tbl.ac_chr, tbl, prev_dc_cr, bw);
        }
    }

    bw.flush();
    detail::write_be16(out, 0xFFD9); // EOI
    return true;
}

} // namespace nestbox::cam
