#include <cleat/test.h>
#include <cleat/seri/pattern.h>
#include "seri_token_vec.h"

#define LINESCOPE_INTERNAL2(a, b) a##_##b
#define LINESCOPE_INTERNAL(...) LINESCOPE_INTERNAL2(__VA_ARGS__)
#define LINESCOPE(...) LINESCOPE_INTERNAL(__VA_ARGS__, __LINE__)

#define test_pattern_ser(value, ...) \
    VecSeriToken LINESCOPE(_serialized_tokens) = vec_seri_token_init(); \
    TokenVecSerializer LINESCOPE(_ser) = token_vec_serializer_make(&LINESCOPE(_serialized_tokens)); \
    seri_serialize(&LINESCOPE(_ser).ser, value) if_ok { \
        VecSeriToken _expected_tokens = c_init(vec_seri_token, __VA_ARGS__); \
        cstr _expected_str = cstr_d(_expected_tokens); \
        cstr _serialized_str = cstr_d(LINESCOPE(_serialized_tokens)); \
        if (cstr_cmp(&_serialized_str, &_expected_str) != 0) \
            test_fail_strings( \
                cstr_d("serializing ", #value), \
                cstr_clone(_serialized_str), \
                cstr_clone(_expected_str)); \
        c_drop(cstr, &_expected_str, &_serialized_str); \
        vec_seri_token_drop(&_expected_tokens); \
    } if_err (e) \
        test_fail_with_error("deserializing", e); \
    vec_seri_token_drop(&LINESCOPE(_serialized_tokens)); \
    token_vec_serializer_drop(&LINESCOPE(_ser));

#define test_pattern_de_matches(pattern, ...) \
    VecSeriToken LINESCOPE(_input_tokens) = c_init(vec_seri_token, __VA_ARGS__); \
    TokenVecDeserializer LINESCOPE(_de) = token_vec_deserializer_make(&LINESCOPE(_input_tokens)); \
    seri_deserialize(&LINESCOPE(_de).de, pattern) if_err (e) test_fail_with_error("deserializing", e); \
    token_vec_deserializer_drop(&LINESCOPE(_de)); \
    vec_seri_token_drop(&LINESCOPE(_input_tokens));

#define test_pattern_de_fails(pattern, ...) \
    VecSeriToken LINESCOPE(_input_tokens) = c_init(vec_seri_token, __VA_ARGS__); \
    TokenVecDeserializer LINESCOPE(_de) = token_vec_deserializer_make(&LINESCOPE(_input_tokens)); \
    seri_deserialize(&LINESCOPE(_de).de, pattern) if_ok \
        test_fail_strings(cstr_lit(#pattern), cstr_lit("to not match"), cstr_d(LINESCOPE(_input_tokens))); \
        or_ignore \
    token_vec_deserializer_drop(&LINESCOPE(_de)); \
    vec_seri_token_drop(&LINESCOPE(_input_tokens));

test(pattern_match_primatives) {
    test_pattern_ser(nullptr, {seri_token_make(SERI_TOKEN_NULL)});
    test_pattern_ser(true, {seri_token_make(SERI_TOKEN_BOOL, .b = true)});
    test_pattern_ser(false, {seri_token_make(SERI_TOKEN_BOOL, .b = false)});
    test_pattern_ser(22, {seri_token_make(SERI_TOKEN_INT, .i = 22)});
    test_pattern_ser(-7, {seri_token_make(SERI_TOKEN_INT, .i = -7)});
    test_pattern_ser(4.5, {seri_token_make(SERI_TOKEN_FLOAT, .f = 4.5)});
    test_pattern_ser("foo", {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo"))});
    csview bar = c_sv("bar");
    test_pattern_ser(bar, {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar"))});
    test_pattern_ser(cstr_lit("baz"), {seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("baz"))});
}

test(deserialize_primatives) {
    test_pattern_de_matches(nullptr, {seri_token_make(SERI_TOKEN_NULL)});
    test_pattern_de_fails(false, {seri_token_make(SERI_TOKEN_NULL)});
    test_pattern_de_fails("", {seri_token_make(SERI_TOKEN_NULL)});
    test_pattern_de_fails(0, {seri_token_make(SERI_TOKEN_NULL)});
    test_pattern_de_matches(true, {seri_token_make(SERI_TOKEN_BOOL, .b = true)});
    test_pattern_de_matches(false, {seri_token_make(SERI_TOKEN_BOOL, .b = false)});
    test_pattern_de_fails(true, {seri_token_make(SERI_TOKEN_BOOL, .b = false)});
    test_pattern_de_matches(5, {seri_token_make(SERI_TOKEN_INT, .i = 5)});
    test_pattern_de_matches(5, {seri_token_make(SERI_TOKEN_UINT, .u = 5)});
    test_pattern_de_matches(5u, {seri_token_make(SERI_TOKEN_INT, .i = 5)});
    test_pattern_de_matches("foobar", {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foobar"))});
    test_pattern_de_matches("foobar", {seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("foobar"))});
    csview foobar = c_sv("foobar");
    test_pattern_de_matches(foobar, {seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("foobar"))});
    test_pattern_de_matches(cstr_lit("foobar"), {seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("foobar"))});
    test_pattern_de_matches(cstr_lit("foobar"), {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foobar"))});
}

test(deserialize_vec) {
    test_pattern_de_matches((seri_vec, "foo"), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_CSTR, .s = cstr_from("foo")),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_vec, 1, 2, 3), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_vec), {
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches(
        (seri_vec,
            (seri_vec,),
            (seri_vec,
                1,
                2),
            (seri_vec, true)
    ), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_BOOL, .b = true),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_vec), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_vec, 1, 2), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
}

test(deserialize_into_bindings) {
    test_pattern_de_matches((cstr foo), {seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo"))});
    test_cstr_eq(foo, "foo");
    test_pattern_de_matches((i64 bar), {seri_token_make(SERI_TOKEN_INT, .i = -22)});
    test_int_eq(bar, -22);
    test_pattern_de_matches((bool baz), {seri_token_make(SERI_TOKEN_BOOL, .b = true)});
    test_true(baz);
}

test(deserialize_into_bindings_from_vec) {
    test_pattern_de_matches((seri_vec, (cstr foo)), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foobar")),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_cstr_eq(foo, "foobar");
    test_pattern_de_matches((seri_vec,
        (double a),
        (double b),
        (double c),
    ), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_FLOAT, .f = 7),
            seri_token_make(SERI_TOKEN_FLOAT, .f = 8.5),
            seri_token_make(SERI_TOKEN_FLOAT, .f = -10),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_true(a == 7);
    test_true(b == 8.5);
    test_true(c == -10);
    test_pattern_de_matches((seri_vec, (seri_vec, (seri_vec, (bool x)))), {
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_BOOL, .b = true),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_true(x);
}

test(serialize_vec) {
    test_pattern_ser((seri_vec, 1, 2, 3), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_ser((seri_vec), {
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_ser((seri_vec,), {
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_ser((seri_vec, "foo",), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_ser(
        (seri_vec,
            (seri_vec,),
            (seri_vec,
                1,
                2),
            (seri_vec, true)
    ), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_BOOL, .b = true),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
}

test(serialize_map) {
    test_pattern_ser((seri_map), {
        seri_token_make(SERI_TOKEN_MAP),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_ser((seri_map, ("foo", 1)), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_ser((seri_map,
        ("foo", 1),
        ("bar", 2),
        ("baz", 3),
        (4, true),
    ), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("baz")),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
            seri_token_make(SERI_TOKEN_INT, .i = 4),
                seri_token_make(SERI_TOKEN_BOOL, .b = true),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_ser((seri_map,
        ("foo", (seri_map,
            ("bar", (seri_map,
                ("baz", (seri_map)),
            ))
        )),
    ), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_MAP),
                    seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                        seri_token_make(SERI_TOKEN_MAP),
                            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("baz")),
                                seri_token_make(SERI_TOKEN_MAP),
                                seri_token_make(SERI_TOKEN_END_CONTAINER),
                        seri_token_make(SERI_TOKEN_END_CONTAINER),
                seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
}

test(deserialize_map) {
    test_pattern_de_matches((seri_map), {
        seri_token_make(SERI_TOKEN_MAP),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_map, ("foo", 1)), {
        seri_token_make(SERI_TOKEN_MAP),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_map,), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_map, ("foo", 1)), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_map,
        ("foo", 1),
        ("bar", 2),
    ), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_map,
        ("foo", 1),
        ("bar", 2),
    ), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_map,
        ("foo", 1),
        ("bar", 2),
        ("baz", 3),
    ), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
}

test(deserialize_into_bindings_from_map) {
    test_pattern_de_matches((seri_map, ("foo", (i64 foobar))), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_int_eq(foobar, 1);
    test_pattern_de_matches((seri_map,
        ("foo", (cstr foo)),
        ("bar", (cstr bar)),
    ), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("abc")),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("xyz")),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_cstr_eq(foo, "xyz");
    test_cstr_eq(bar, "abc");
    test_pattern_de_matches((seri_map,
        ("wibble", "wobble"),
        ((cstr other_key), (cstr other_val)),
    ), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("wibble")),
                seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("wobble")),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("123")),
                seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("456")),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_cstr_eq(other_key, "123");
    test_cstr_eq(other_val, "456");
}

test(deserialize_any) {
    test_pattern_de_matches(seri_any, {
        seri_token_make(SERI_TOKEN_INT, .i = 1),
    });
    test_pattern_de_matches((seri_map, (seri_any, seri_any)), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_map, (seri_any, 1)), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_map, ("foo", seri_any)), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_VEC),
                    seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("bar")),
                seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_vec, seri_any, seri_any, seri_any), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_vec, seri_any, seri_any, seri_any), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_vec, seri_any, seri_any, seri_any), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_INT, .i = 3),
            seri_token_make(SERI_TOKEN_INT, .i = 4),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
}

test(deserialize_vec_etc) {
    test_pattern_de_matches((seri_vec, 1, seri_etc), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_vec, seri_etc), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_vec, (seri_vec, 1, 2, 3, seri_etc), 4), {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
            seri_token_make(SERI_TOKEN_INT, .i = 4),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
}

test(deserialize_map_etc) {
    test_pattern_de_matches((seri_map, seri_etc), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foobarbaz")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_map, ("bar", 2), seri_etc), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("baz")),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_matches((seri_map, ("bar", 2), ("foo", 1), seri_etc), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("baz")),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_map, ("bar", 2), ("foo", 10), seri_etc), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("baz")),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    test_pattern_de_fails((seri_map, ("bar", 2), ("beep", 1), seri_etc), {
        seri_token_make(SERI_TOKEN_MAP),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
            seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("baz")),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
}
