#include <cleat/test.h>
#include <cleat/test_docs_code.h>
#include <cleat/subproc.h>
#include <cleat/failable.h>

static void test_code_block_c(TestCtx* test_ctx, TestDocsCodeBlockData const* data) {
    cstr result_stderr;
    int result_code;
    try (run_subproc((SubprocArgs){
        .cmd = {
            "gcc", cstr_str(&data->code_path), "-fsyntax-only",
            "-Istc/include", "-Iinclude", "-std=c2x",
            "-fdiagnostics-color=always",
            "-Wall", "-Wextra", "-Wpedantic", "-Werror", "-Wno-unused-function",
        },
        .stderr = &result_stderr,
        .exit_code = &result_code,
    })) or_panic;
    if (result_code != 0) {
        test_fail_message(
            "%s:%ld: code failed to compile \n\n%s",
            cstr_str(&data->docs_path), data->docs_line, cstr_str(&result_stderr)
        );
    }
    cstr_drop(&result_stderr);
}

static void test_code_block_impl(TestCtx* test_ctx, TestDocsCodeBlockData const* data) {
    if (cstr_equals(&data->language, "bash") ||
        cstr_equals(&data->language, "meson") ||
        cstr_equals(&data->language, "text")
    ) {
        // Ignore
    } else if (cstr_equals(&data->language, "c")) {
        test_code_block_c(test_ctx, data);
    } else {
        test_fail_message(
            "%s:%ld: unsupported language '%s'",
            cstr_str(&data->docs_path),
            data->docs_line,
            cstr_str(&data->language)
        );
        return;
    }
}

register_dynamic_tests {
    test_docs_code_register_directory(c_sv("docs"), test_code_block_impl);
    test_docs_code_register_directory(c_sv("."), test_code_block_impl);
}
