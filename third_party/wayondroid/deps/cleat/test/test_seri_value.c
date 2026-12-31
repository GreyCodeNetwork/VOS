#include "cleat/test.h"
#include "seri_token_vec.h"

#define test_value_ser(value, ...) do { \
    SeriValue _tmp_value = value; \
    VecSeriToken _expected_tokens = c_init(vec_seri_token, __VA_ARGS__); \
    cstr _expected_str = cstr_d(_expected_tokens); \
    VecSeriToken _serialized_tokens = vec_seri_token_init(); \
    TokenVecSerializer ser = token_vec_serializer_make(&_serialized_tokens); \
    try (serialize_seri_value(&ser.ser, &_tmp_value)) if_ok { \
        cstr _serialized_str = cstr_d(_serialized_tokens); \
        if (cstr_cmp(&_serialized_str, &_expected_str) != 0) { \
            test_fail_strings( \
                cstr_d("serializing ", _tmp_value), \
                cstr_clone(_expected_str), \
                cstr_clone(_serialized_str)); \
        } \
        cstr_drop(&_serialized_str); \
    } test_ok; \
    token_vec_serializer_drop(&ser); \
    seri_value_drop(&_tmp_value); \
    cstr_drop(&_expected_str); \
    vec_seri_token_drop(&_expected_tokens); \
    vec_seri_token_drop(&_serialized_tokens); \
} while (0)

#define test_value_de(value, ...) do { \
    SeriValue _expected_value = value; \
    VecSeriToken _tmp_tokens = c_init(vec_seri_token, __VA_ARGS__); \
    TokenVecDeserializer de = token_vec_deserializer_make(&_tmp_tokens); \
    try (SeriValue _deserialized_value, deserialize_seri_value(&de.de, &_deserialized_value)) if_ok { \
        if (seri_value_cmp(&_deserialized_value, &_expected_value) != 0) \
            test_fail_strings( \
                cstr_d("deserializing ", _tmp_tokens), \
                cstr_d(_expected_value), \
                cstr_d(_deserialized_value)); \
        seri_value_drop(&_deserialized_value); \
    } test_ok; \
    token_vec_deserializer_drop(&de); \
    vec_seri_token_drop(&_tmp_tokens); \
    seri_value_drop(&_expected_value); \
} while (0)

#define test_value_ser_de(value, ...) do { \
    test_value_ser(value, __VA_ARGS__); \
    test_value_de(value, __VA_ARGS__); \
} while (0)

test(serialize_null) {
    test_value_ser_de(
        seri_value_null,
        {seri_token_make(SERI_TOKEN_NULL)}
    );
}

test(serialize_bool) {
    test_value_ser_de(
        seri_value_bool(true),
        {seri_token_make(SERI_TOKEN_BOOL, .b = true)}
    );
    test_value_ser_de(
        seri_value_bool(false),
        {seri_token_make(SERI_TOKEN_BOOL, .b = false)}
    );
}

test(serialize_numbers) {
    test_value_ser_de(
        seri_value_int(-22),
        {seri_token_make(SERI_TOKEN_INT, .i = -22)}
    );
    test_value_ser_de(
        seri_value_float(7.5),
        {seri_token_make(SERI_TOKEN_FLOAT, .f = 7.5)}
    );
}

test(deserialize_number_out_of_range_of_signed_i64) {
    test_value_de(
        seri_value_float(9223372036854775808.0),
        {seri_token_make(SERI_TOKEN_UINT, .u = 9223372036854775808ull)}
    );
}

test(serialize_strings) {
    test_value_ser_de(
        seri_value_s(cstr_lit("foobar")),
        {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foobar"))}
    );
    test_value_ser_de(
        seri_value_s(cstr_lit("foobar")),
        {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foobar"))}
    );
    test_value_ser_de(
        seri_value_s(cstr_lit("foobar this is a long string")),
        {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foobar this is a long string"))}
    );
    test_value_de(
        seri_value_s(cstr_lit("foobar")),
        {seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("foobar"))}
    );
}

test(serialize_vec) {
    test_value_ser_de(
        seri_value_vec_init(),
        {
            seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
    test_value_ser_de(
        seri_value_vec(
            seri_value_int(7),
        ),
        {
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_INT, .i = 7),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
    test_value_ser_de(
        seri_value_vec(
            seri_value_s(cstr_lit("hello")),
            seri_value_vec(
                seri_value_int(1),
                seri_value_int(2),
                seri_value_int(3),
            ),
        ),
        {
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("hello")),
                seri_token_make(SERI_TOKEN_VEC),
                    seri_token_make(SERI_TOKEN_INT, .i = 1),
                    seri_token_make(SERI_TOKEN_INT, .i = 2),
                    seri_token_make(SERI_TOKEN_INT, .i = 3),
                seri_token_make(SERI_TOKEN_END_CONTAINER),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
}

test(deserialize_map) {
    test_value_de(
        seri_value_map(
            {"foo", seri_value_int(7)},
            {"bar", seri_value_int(8)},
        ),
        {
            seri_token_make(SERI_TOKEN_MAP),
                seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")), seri_token_make(SERI_TOKEN_INT, .i = 7),
                seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")), seri_token_make(SERI_TOKEN_INT, .i = 8),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
    test_value_de(
        seri_value_map(
            {"1", seri_value_bool(true)},
            {"2", seri_value_bool(false)},
            {"3", seri_value_null},
        ),
        {
            seri_token_make(SERI_TOKEN_MAP),
                seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("1")), seri_token_make(SERI_TOKEN_BOOL, .b = true),
                seri_token_make(SERI_TOKEN_INT, .i = 2), seri_token_make(SERI_TOKEN_BOOL, .b = false),
                seri_token_make(SERI_TOKEN_UINT, .u = 3), seri_token_make(SERI_TOKEN_NULL),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
}

test(deserialize_variant) {
    test_value_de(
        seri_value_str("foo"),
        {
            seri_token_make(SERI_TOKEN_VARIANT),
                seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
    test_value_de(
        seri_value_vec(
            seri_value_str("bar"),
            seri_value_null,
        ),
        {
            seri_token_make(SERI_TOKEN_VARIANT),
                seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("bar")),
                seri_token_make(SERI_TOKEN_NULL),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
    test_value_de(
        seri_value_vec(
            seri_value_str("baz"),
            seri_value_vec(
                seri_value_int(1),
                seri_value_int(2),
                seri_value_float(3),
            ),
        ),
        {
            seri_token_make(SERI_TOKEN_VARIANT),
                seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("baz")),
                seri_token_make(SERI_TOKEN_VEC),
                    seri_token_make(SERI_TOKEN_INT, .i = 1),
                    seri_token_make(SERI_TOKEN_UINT, .u = 2),
                    seri_token_make(SERI_TOKEN_FLOAT, .f = 3),
                seri_token_make(SERI_TOKEN_END_CONTAINER),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        }
    );
}

test(vec_at_index_equal_size_is_out_of_range) {
    SeriValue v = seri_value_vec(
        seri_value_int(10),
        seri_value_int(20),
    );
    // The vec has size 2, so index 2 is out of range and must be reported as an error.
    // The bound check uses `i > size` instead of `i >= size`, so index==size wrongly
    // succeeds and returns &data[size] (a one-past-the-end pointer).
    bool errored = false;
    try (SeriValue const* got, seri_value_vec_at(&v, 2, &got)) if_ok {
        test_fail_message("expected out-of-range error for index 2, got tag %d", (int)got->tag);
    } if_err (e) {
        errored = true;
    }
    test_true(errored);
    seri_value_drop(&v);
}

test(uncapped_vec_fails_to_deserialize) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_UINT, .u = 2),
            seri_token_make(SERI_TOKEN_FLOAT, .f = 3),
        //seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    SeriValue result;
    try (deserialize_seri_value(&de.de, &result)) test_err (ErrorBase, "EOF with open vec");
    seri_deserializer_drop(&de.de);
    vec_seri_token_drop(&tokens);
}

test(variant_with_extra_members_fails_to_deserialize) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VARIANT),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    SeriValue result;
    try (deserialize_seri_value(&de.de, &result)) test_err (ErrorBase, "more than two items in variant");
    seri_deserializer_drop(&de.de);
    vec_seri_token_drop(&tokens);
}

test(variant_with_no_members_fails_to_deserialize) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VARIANT),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    SeriValue result;
    try (deserialize_seri_value(&de.de, &result)) test_err (ErrorBase, "end is not stringish");
    seri_deserializer_drop(&de.de);
    vec_seri_token_drop(&tokens);
}
