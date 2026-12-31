#include <cleat/test.h>
#include <cleat/common_macros.h>
#include <cleat/base64.h>
#include <cleat/failable.h>

#define test_base64(params, decoded, encoded) do { \
    cstr buf = cstr_null; \
    base64_encode_append(params, c_sv(decoded), &buf); \
    test_cstr_eq(buf, encoded); \
    buf = cstr_null; \
    try (base64_decode_append(params, c_sv(encoded), &buf)) test_ok; \
    test_cstr_eq(buf, decoded); \
} while (0)

test(base64_standard) {
    test_base64(base64_standard_params, "", "");
    test_base64(base64_standard_params, "a", "YQ==");
    test_base64(base64_standard_params, "foobar", "Zm9vYmFy");
    test_base64(base64_standard_params,
        "1234567890qwertyuiopasdfghjklzxcvbnmQWEERTYUIOPASDFGHJKLZXCVBNM`-+./,<>()$^=@{}|",
        "MTIzNDU2Nzg5MHF3ZXJ0eXVpb3Bhc2RmZ2hqa2x6eGN2Ym5tUVdFRVJUWVVJT1BBU0RGR0hKS0xaWENWQk5NYC0rLi8sPD4oKSRePUB7fXw="
    );
    test_base64(base64_standard_params,
        "\xdf\x92\x61\xFF\x49\x13\x38\x81\xad\xa3\xed\xed\xf3\x22\x6b\x09",
        "35Jh/0kTOIGto+3t8yJrCQ=="
    );
}

test(base64_url) {
    test_base64(base64_url_params, "", "");
    test_base64(base64_url_params, "a", "YQ");
    test_base64(base64_url_params, "foobar", "Zm9vYmFy");
    test_base64(base64_url_params,
        "1234567890qwertyuiopasdfghjklzxcvbnmQWEERTYUIOPASDFGHJKLZXCVBNM`-+./,<>()$^=@{}|",
        "MTIzNDU2Nzg5MHF3ZXJ0eXVpb3Bhc2RmZ2hqa2x6eGN2Ym5tUVdFRVJUWVVJT1BBU0RGR0hKS0xaWENWQk5NYC0rLi8sPD4oKSRePUB7fXw"
    );
    test_base64(base64_url_params,
        "\xdf\x92\x61\xFF\x49\x13\x38\x81\xad\xa3\xed\xed\xf3\x22\x6b\x09",
        "35Jh_0kTOIGto-3t8yJrCQ"
    );

    cstr buf = cstr_null;
    try (base64_decode_append(base64_url_params, c_sv("#"), &buf))
        test_err (Base64DecodeError, "invalid base64-encoded string");
    try (base64_decode_append(base64_url_params, c_sv("sdfjsllfs/sdfjsl"), &buf))
        test_err (Base64DecodeError, "invalid base64-encoded string");
    try (base64_decode_append(base64_url_params, c_sv("a==="), &buf))
        test_err (Base64DecodeError, "invalid base64-encoded string");
}

test(base64_decode_high_bit_byte_no_oob) {
    // The decode_alphabet is only 128 entries. A high-bit (>= 0x80) input byte must be
    // rejected as invalid, not used to index past the end of the table.
    cstr buf = cstr_null;
    try (base64_decode_append(base64_standard_params, c_sv("\x80\x80\x80\x80"), &buf))
        test_err (Base64DecodeError, "invalid base64-encoded string");
    // A high-bit byte at the padding-strip position (last byte) also must not read OOB.
    buf = cstr_null;
    try (base64_decode_append(base64_standard_params, c_sv("AAA\xFF"), &buf))
        test_err (Base64DecodeError, "invalid base64-encoded string");
}
