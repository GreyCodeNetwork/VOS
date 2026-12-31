#include <cleat/test.h>
#include <cleat/display.h>
#include <cleat/uri.h>
#include <cleat/string_helpers.h>
#include <cleat/common_macros.h>
#include <cleat/generic/types.h>
#include <math.h>

#undef DISPLAYABLES
#define DISPLAYABLES \
    CORE_DISPLAYABLES, \
    STRING_COLLECTION_DISPLAYABLES, \
    CustomStruct: custom_struct_display, \
    HMapCustomStruct: hmap_custom_struct_display, \
    ArcCustomStruct: arc_custom_struct_display, \
    BoxCustomStruct: box_custom_struct_display

typedef struct CustomStruct CustomStruct;
declare_display(CustomStruct, custom_struct);

g_declare_hmap(i32, CustomStruct, custom_struct);
declare_display(HMapCustomStruct, smap_custom_struct, static);

struct CustomStruct {
    const char* str;
    bool* dropped;
};

static CustomStruct custom_struct_make(const char* str, bool* dropped) {
    return (CustomStruct){
        .str = strdup(str),
        .dropped = dropped,
    };
}

static void custom_struct_drop(CustomStruct* me) {
    if (my dropped) {
        *my dropped = true;
    }
    free((void*)my str);
}

#define g_key i32, i32
#define g_valclass CustomStruct, custom_struct
#define g_no_clone
#define g_display
#define g_declared
#include <cleat/generic/hmap.h>

#define g_keyclass CustomStruct, custom_struct
#define g_display
#include <cleat/generic/arc.h>

#define g_keyclass CustomStruct, custom_struct
#define g_display
#define g_no_clone
#include <cleat/generic/box.h>

impl_display_class(CustomStruct, custom_struct) {
    return display_sequence(d, "custom(", my str, ")");
}

test(cstr_d) {
    cstr display_result; // If we put the raw display expressions in the test it tries to stringify them, and then we
                         // get an error because the strings are too long.
    display_result = cstr_d("number: ", 7, ", bool: ", true);
    test_cstr_eq(display_result, "number: 7, bool: true");
    cstr a = cstr_from("a");
    display_result = cstr_d("a: ", a, ", b: ", cstr_from("b"), ", null: ", cstr_null);
    test_cstr_eq(display_result, "a: \"a\", b: \"b\", null: \"\"");
    cstr_drop(&a);
    bool custom_dropped = false;
    display_result = cstr_d("custom: ", consume_d(custom_struct_make("foo", &custom_dropped)));
    test_cstr_eq(display_result, "custom: custom(foo)");
    test_true(custom_dropped);
    custom_dropped = false;
    CustomStruct custom = custom_struct_make("bar", &custom_dropped);
    test_cstr_eq(cstr_d(custom), "custom(bar)");
    test_false(custom_dropped);
    custom_struct_drop(&custom);
    display_result = cstr_d(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19);
    test_cstr_eq(display_result, "12345678910111213141516171819");
}

test(primitives) {
    cstr display_result;
    display_result = cstr_d((i32)1, (u32)2, (i64)3, (u64)4, (char)'x', true, false);
    test_cstr_eq(display_result, "1234xtruefalse");
    display_result = cstr_d(
        (i32)2147483647, " ", (i32)-2147483648, " ", (u32)4294967295, " ",
        (i64)9223372036854775807, " ", (i64)(-9223372036854775807 - 1), " ",
        (u64)(9223372036854775807u * 2 + 1)
    );
    test_cstr_eq(
        display_result,
        "2147483647 -2147483648 4294967295 9223372036854775807 -9223372036854775808 18446744073709551615"
    );
    display_result = cstr_d(
        0.0, " ", (float)-4.25, " ",
        47e28, " ", 3.4810032e-20, " ", 4.83203e-2, " ",
        NAN, " ", -INFINITY
    );
    test_cstr_eq(display_result, "0 -4.25 4.7e+29 3.4810032e-20 0.0483203 nan -inf");
    display_result = cstr_d((void*)nullptr, " ", (void*)22);
    test_cstr_eq(display_result, "(nil) 0x16");
}

test(print) {
    test_capture {
        println(1, "2", cstr_from("3"));
        println();
        print("foo ");
        print(consume_d(custom_struct_make("bar", nullptr)));
        print(nl, true, false);
    }
    test_captured_eq("12\"3\"\n\nfoo custom(bar)\ntruefalse", "", 0);
}

test(str_vec) {
    cstr display_result;
    display_result = cstr_d(consume_d(c_init(vec_str, {"foo", "bar", "baz"})));
    test_cstr_eq(display_result, "[\"foo\", \"bar\", \"baz\"]");
    display_result = cstr_d(consume_d(vec_str_init()));
    test_cstr_eq(display_result, "[]");
    display_result = cstr_d(((DisplayCtx){.multiline = true}), consume_d(c_init(vec_cstr, {"foo", "bar", "baz"})));
    test_cstr_eq(display_result, "[\n  \"foo\",\n  \"bar\",\n  \"baz\",\n]");
    display_result = cstr_d(((DisplayCtx){.multiline = true}), consume_d(vec_str_init()));
    test_cstr_eq(display_result, "[]");
}

test(hset_cstr) {
    cstr display_result;
    display_result = cstr_d(consume_d(c_init(hset_cstr, {"foo", "bar", "baz", "bar"})));
    test_cstr_eq(display_result, "{\"bar\", \"baz\", \"foo\"}");
    display_result = cstr_d(consume_d(hset_cstr_init()));
    test_cstr_eq(display_result, "{}");
    display_result = cstr_d(((DisplayCtx){.multiline = true}), consume_d(c_init(hset_cstr, {"foo", "bar", "baz", "bar"})));
    test_cstr_eq(display_result, "{\n  \"bar\",\n  \"baz\",\n  \"foo\",\n}");
    display_result = cstr_d(((DisplayCtx){.multiline = true}), consume_d(hset_cstr_init()));
    test_cstr_eq(display_result, "{}");
}

test(hmap_int_custom) {
    cstr display_result;
    display_result = cstr_d(consume_d(c_init(hmap_custom_struct, {
        {3, custom_struct_make("foo", nullptr)},
        {-77, custom_struct_make("bar", nullptr)},
    })));
    test_cstr_eq(display_result, "{-77: custom(bar), 3: custom(foo)}");
    display_result = cstr_d(
        ((DisplayCtx){.multiline = true}),
        consume_d(c_init(hmap_custom_struct, {
            {3, custom_struct_make("foo", nullptr)},
            {-77, custom_struct_make("bar", nullptr)},
        }))
    );
    test_cstr_eq(display_result, "{\n  -77: custom(bar),\n  3: custom(foo),\n}");
}

test(arc) {
    cstr display_result;
    ArcCustomStruct arc = arc_custom_struct_make(custom_struct_make("foo", nullptr));
    display_result = cstr_d(consume_d(arc));
    test_regex_matches(cstr_sv(&display_result), "ArcCustomStruct\\(0x[a-f0-9]+\\)");
    cstr_drop(&display_result);
}

test(box) {
    cstr display_result;
    BoxCustomStruct box = box_custom_struct_make(custom_struct_make("foo", nullptr));
    display_result = cstr_d(consume_d(box));
    test_cstr_eq(display_result, "-> custom(foo)");
}
