#include <cleat/test.h>
#include <cleat.h>
#include <cleat/filesystem.h>
#include <cleat/subproc.h>
#include <cleat/seri/json.h>

#undef DISPLAYABLES
#define DISPLAYABLES \
    CORE_DISPLAYABLES, \
    SeriValue: seri_value_display

typedef struct JsonTest JsonTest;
struct JsonTest {
    cstr json_path;
    enum {
        JSON_SHOULD_SUCCEED,
        JSON_SHOULD_FAIL,
        JSON_UNDEFINED,
    } expected;
};

void test_json_impl(TestCtx* test_ctx, void const* test_data) {
    JsonTest const* data = test_data;
    try (cstr contents, fs_read_file(fs, cstr_sv(&data->json_path), &contents)) or_panic;
    JsonDeserializer de = json_deserializer_make(cstr_sv(&contents));
    try (SeriValue value, deserialize_seri_value(&de.de, &value)) if_ok {
        if (data->expected == JSON_SHOULD_FAIL) {
            cstr val_str = cstr_d(value);
            test_fail_message(
                "%s expected to fail to parse, but parsed to %s",
                cstr_str(&data->json_path),
                cstr_str(&val_str)
            );
            cstr_drop(&val_str);
        }
        seri_value_drop(&value);
    } if_err (e) {
        if (data->expected == JSON_SHOULD_SUCCEED) {
            cstr err_str = error_base_get_message(e);
            test_fail_message(
                "%s expected to parse, but produced error %s",
                cstr_str(&data->json_path),
                cstr_str(&err_str)
            );
            cstr_drop(&err_str);
        }
    }
    cstr_drop(&contents);
    json_deserializer_drop(&de);
}

void test_json_drop(void* test_data) {
    JsonTest* me = test_data;
    cstr_drop(&my json_path);
    free(me);
}

register_dynamic_tests {
    if (!fs_exists(fs, c_sv("test"))) {
        panic("test directory does not exist");
    }
    if (!fs_exists(fs, c_sv("test/JSONTestSuite"))) {
        fprintf(stderr, "Cloning thirdparty JSON test suite repo...\n");
        try (run_subproc((SubprocArgs){
            .cmd = {
                "git", "clone", "--depth", "1", "--single-branch",
                "https://github.com/nst/JSONTestSuite.git",
                "test/JSONTestSuite"
            },
            .output_passthrough = true,
            .err_if_nonzero = true,
        })) or_panic;
    }
    for_each (item, fs_listdir, fs, c_sv("test/JSONTestSuite/test_parsing")) {
        if (csview_ends_with(item.name, ".json")) {
            int expected;
            if (csview_starts_with(item.name, "y_")) {
                expected = JSON_SHOULD_SUCCEED;
            } else if (csview_starts_with(item.name, "n_")) {
                expected = JSON_SHOULD_FAIL;
            } else if (csview_starts_with(item.name, "i_")) {
                expected = JSON_UNDEFINED;
            } else {
                register_test_problem(
                    c_sv("JSONTestSuite"),
                    item.name,
                    cstr_lit("file name starts with invalid prefix")
                );
                continue;
            }
            register_test(c_sv("JSONTestSuite"), item.name, test_json_impl, test_json_drop, c_new(JsonTest, {
                .json_path = cstr_from_sv(item.path),
                .expected = expected,
            }));
        }
    }
}
