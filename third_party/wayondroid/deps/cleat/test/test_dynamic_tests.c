#include <cleat/test.h>
#include <stc/cstr.h>

typedef struct DynamicData {
    cstr a;
    cstr b;
} DynamicData;

void dynamic_impl(TestCtx* test_ctx, void const* test_data) {
    DynamicData const* data = test_data;
    test_cstr_eq(cstr_clone(data->a), cstr_str(&data->b));
}

void dynamic_drop(void* test_data) {
    DynamicData* data = test_data;
    cstr_drop(&data->a);
    cstr_drop(&data->b);
    free(data);
}

register_dynamic_tests {
    register_test(
        test_module_from_file(__FILE__),
        c_sv("dynamic 1"),
        dynamic_impl,
        dynamic_drop,
        c_new(DynamicData, {
            .a = cstr_lit("foobar"),
            .b = cstr_lit("foobar"),
        }
    ));
    register_test(
        test_module_from_file(__FILE__),
        c_sv("dynamic 2"),
        dynamic_impl,
        dynamic_drop,
        c_new(DynamicData, {
            .a = cstr_lit("wibblewobble"),
            .b = cstr_lit("wibblewobble"),
        }
    ));
}

register_dynamic_tests {
    register_test(
        test_module_from_file(__FILE__),
        c_sv("dynamic 3"),
        dynamic_impl,
        dynamic_drop,
        c_new(DynamicData, {
            .a = cstr_lit("beep"),
            .b = cstr_lit("beep"),
        }
    ));
}
