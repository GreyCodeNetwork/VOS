#include <cleat/test.h>
#include <cleat.h>
#include <cleat/seri/json.h>
#include <math.h>

#undef DISPLAYABLES
#define DISPLAYABLES \
    CORE_DISPLAYABLES, \
    SeriValue:    seri_value_display, \
    SeriToken:    seri_token_display, \
    VecSeriToken: vec_seri_token_display

#define test_value_eq(expr, expected) do { \
    SeriValue _tmp_value = expr; \
    SeriValue _tmp_expected = expected; \
    if (seri_value_cmp(&_tmp_value, &_tmp_expected) != 0) \
        test_fail_strings(cstr_lit(#expr), cstr_d(_tmp_expected), cstr_d(_tmp_value)); \
    seri_value_drop(&_tmp_value); \
    seri_value_drop(&_tmp_expected); \
} while (0)

#define test_json_ser(json, value) do { \
    try (cstr serialized, into_json(value, &serialized)) test_ok_or_bail; \
    test_cstr_eq(serialized, json); \
} while (0)

#define test_json_de(json, value) do { \
    try (SeriValue deserialized, parse_json(c_sv(json), &deserialized)) test_ok_or_bail; \
    test_value_eq(deserialized, value); \
} while (0)

#define test_json_ser_de(json, value) do { \
    test_json_ser(json, value); \
    test_json_de(json, value); \
} while (0)

#define test_json_de_token(json, token) do { \
    JsonDeserializer _tmp_de = json_deserializer_make(c_sv(json)); \
    SeriToken _tmp_expected = token; \
    try (SeriToken _tmp_token, deserialize_token(&_tmp_de.de, &_tmp_token)) test_ok_or_bail; \
    if (seri_token_cmp(&_tmp_token, &_tmp_expected) != 0) \
        test_fail_strings(cstr_lit(#json), cstr_d(_tmp_expected), cstr_d(_tmp_token)); \
    seri_token_drop(&_tmp_expected); \
    seri_token_drop(&_tmp_token); \
    seri_deserializer_drop(&_tmp_de.de); \
} while (0)

test(json_null) {
    test_json_ser_de("null", seri_value_null);
}

test(json_bool) {
    test_json_ser_de("true", seri_value_bool(true));
    test_json_ser_de("false", seri_value_bool(false));
}

test(json_int) {
    test_json_ser_de("0", seri_value_int(0));
    test_json_ser_de("12", seri_value_int(12));
    test_json_ser_de("-123", seri_value_int(-123));
    test_json_ser_de("17179869185", seri_value_int(17179869185));
    test_json_ser_de("0", seri_value_int(0));
}

test(json_deserialize_weird_numbers) {
    test_json_de_token("5",     seri_token_make(SERI_TOKEN_INT,     .i = 5));
    test_json_de_token("-5",    seri_token_make(SERI_TOKEN_INT,     .i = -5));
    test_json_de_token("5.5",   seri_token_make(SERI_TOKEN_FLOAT,   .f = 5.5));
    test_json_de_token("5.0",   seri_token_make(SERI_TOKEN_FLOAT,   .f = 5));
    test_json_de_token("9223372036854775808",   seri_token_make(SERI_TOKEN_UINT,    .u = 9223372036854775808ull));
    test_json_de_token("9223372036854775808.0", seri_token_make(SERI_TOKEN_FLOAT,   .f = 9223372036854775808.0));
    test_json_de_token("18446744073709551616",  seri_token_make(SERI_TOKEN_FLOAT,   .f = 18446744073709551616.0));
}

test(json_float) {
    test_json_ser("0", seri_value_float(0.0));
    test_json_ser("1", seri_value_float(1.0));
    test_json_ser_de("0.5", seri_value_float(0.5));
    test_json_ser_de("0.05", seri_value_float(0.05));
    test_json_ser_de("1e+28", seri_value_float(1e28));
    cstr json;
    try (into_json(seri_value_float(INFINITY), &json)) test_err (ErrorBase, "invalid JSON float: inf");
    try (into_json(seri_value_float(-INFINITY), &json)) test_err (ErrorBase, "invalid JSON float: -inf");
    try (into_json(seri_value_float(NAN), &json)) test_err (ErrorBase, "invalid JSON float: nan");
}

test(json_string) {
    test_json_ser_de("\"\"", seri_value_str(""));
    test_json_ser_de("\"a\"", seri_value_str("a"));
    test_json_ser_de("\"hello\"", seri_value_str("hello"));
    test_json_ser_de("\"  x y \"", seri_value_str("  x y "));
    test_json_ser_de("\"foo\\nbar\"", seri_value_str("foo\nbar"));
    test_json_ser_de("\"foo\\r\\nbar\\r\\n\"", seri_value_str("foo\r\nbar\r\n"));
    test_json_ser_de("\"\\n\"", seri_value_str("\n"));
    test_json_ser_de("\"😊\"", seri_value_str("😊"));
    test_json_de("\"\\u2764\\uFE0F\"", seri_value_str("❤️"));
}

test(json_surrogate_pair_decodes_to_astral_char) {
    // A valid JSON UTF-16 surrogate pair encoding U+1F600 (😀). Each \u escape is decoded
    // independently and lone surrogates are dropped, so this silently produces an empty
    // string instead of the intended 4-byte UTF-8 character.
    test_json_de("\"\\uD83D\\uDE00\"", seri_value_str("😀"));
}

test(json_array) {
    test_json_ser_de("[]", seri_value_vec_init());
    test_json_ser_de("[1]", seri_value_vec(seri_value_int(1)));
    test_json_ser_de("[1, 2, 3]", seri_value_vec(seri_value_int(1), seri_value_int(2), seri_value_int(3)));
    test_json_ser_de("[\"1, 2\"]", seri_value_vec(seri_value_str("1, 2")));
    test_json_ser_de("[[], [1]]", seri_value_vec(seri_value_vec_init(), seri_value_vec(seri_value_int(1))));
}

test(json_map) {
    test_json_ser_de("{}", seri_value_map_init());
    test_json_ser_de("{\"foo\": 1}", seri_value_map({"foo", seri_value_int(1)}));
    test_json_de("{\"foo\": 1,\"bar\":true}", seri_value_map(
        {"foo", seri_value_int(1)},
        {"bar", seri_value_bool(true)},
    ));
}

