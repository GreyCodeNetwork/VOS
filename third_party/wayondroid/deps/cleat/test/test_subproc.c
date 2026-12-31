#include <cleat/test.h>
#include <cleat/subproc.h>
#include <cleat/failable.h>
#include <cleat/display.h>

test(true_returns_0) {
    int exit = -1;
    try (run_subproc((SubprocArgs){
        .cmd = {"true"},
        .exit_code = &exit,
    })) test_ok;
    test_int_eq(exit, 0);
}

test(false_returns_1) {
    int exit = -1;
    try (run_subproc((SubprocArgs){
        .cmd = {"false"},
        .exit_code = &exit,
    })) test_ok;
    test_int_eq(exit, 1);
}

test(failing_err_if_nonzero_subprocess_errors) {
    int exit = -1;
    try (run_subproc((SubprocArgs){
        .cmd = {"false"},
        .exit_code = &exit,
        .err_if_nonzero = true,
    })) test_err(ErrorBase, "`false` exited with code 1");
    test_int_eq(exit, 1);
}

test(empty_command_sets_exit_code_on_error) {
    int exit = 123;
    try (run_subproc((SubprocArgs){
        .exit_code = &exit,
    })) test_err(ErrorBase, "subproc command empty");
    test_true(exit != 123);
}

test(echo_prints_to_stdout) {
    cstr out, err;
    try (run_subproc((SubprocArgs){
        .cmd = {"echo", "Hello World!"},
        .stdout = &out,
        .stderr = &err,
        .err_if_nonzero = true,
    })) test_ok;
    test_cstr_eq(out, "Hello World!\n");
    test_cstr_eq(err, "");
}

test(bash_prints_to_stderr) {
    cstr out, err;
    try (run_subproc((SubprocArgs){
        .cmd = {"bash", "-c", "echo 'Hello World!' 1>&2"},
        .stdout = &out,
        .stderr = &err,
        .err_if_nonzero = true,
    })) test_ok;
    test_cstr_eq(out, "");
    test_cstr_eq(err, "Hello World!\n");
}

test(bash_prints_to_both_stdout_and_stderr) {
    cstr out, err;
    try (run_subproc((SubprocArgs){
        .cmd = {"bash", "-c", "echo stderr 1>&2; echo stdout;"},
        .stdout = &out,
        .stderr = &err,
        .err_if_nonzero = true,
    })) test_ok;
    test_cstr_eq(out, "stdout\n");
    test_cstr_eq(err, "stderr\n");
}

test(null_command_entries_are_ignored) {
    cstr out, err;
    try (run_subproc((SubprocArgs){
        .cmd = {"echo", nullptr, "Hello World!"},
        .stdout = &out,
        .stderr = &err,
        .err_if_nonzero = true,
    })) test_ok;
    test_cstr_eq(out, "Hello World!\n");
    test_cstr_eq(err, "");
}

test(much_output_is_handled) {
    cstr out, err;
    try (run_subproc((SubprocArgs){
        .cmd = {"seq", "10000"},
        .stdout = &out,
        .stderr = &err,
        .err_if_nonzero = true,
    })) test_ok;
    test_true(cstr_starts_with(&out, "1\n2\n3\n"));
    test_true(cstr_ends_with(&out, "9999\n10000\n"));
    cstr_drop(&out);
    test_cstr_eq(err, "");
}

static cstr fmt_command_helper(VecStr cmd) {
    DisplayCtx d = DEFAULT_DISPLAY;
    d = subproc_cmd_display(cmd.data, cmd.size, d);
    vec_str_drop(&cmd);
    return display_into_cstr(d);
}

test(format_cmd) {
    test_cstr_eq(fmt_command_helper(c_init(vec_str, {"foo", "bar"})), "foo bar");
    test_cstr_eq(fmt_command_helper(c_init(vec_str, {"foo", nullptr, "bar", nullptr})), "foo bar");
    test_cstr_eq(fmt_command_helper(c_init(vec_str, {"foo", " ", " bar"})), "foo \" \" \" bar\"");
    test_cstr_eq(fmt_command_helper(c_init(vec_str, {""})), "\"\"");
    // format_cmd isn't perfect
    //test_cstr_eq(fmt_command_helper(c_init(vec_str, {"'"})), "\"'\"");
    //test_cstr_eq(fmt_command_helper(c_init(vec_str, {"\""})), "\"\\\"\"");
}
