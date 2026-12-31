#include <cleat/test.h>
#include <cleat/failable.h>
#include <cleat/display.h>
#include <cleat/common_macros.h>
#include <cleat/log.h>

extern ErrorVt const CustomErrorVt;
typedef struct CustomError CustomError;
struct CustomError {
    ErrorBase error;
};
ErrorBase* custom_error_new();

static DisplayCtx custom_error_display(ErrorBase const* error, DisplayCtx d) {
    ignore error;
    return lit_display("CUSTOM ERROR", d);
}

ErrorBase* custom_error_new() {
    return &c_new(CustomError, {
        .error.vt = &CustomErrorVt,
    })->error;
}

ErrorVt const CustomErrorVt = {
    .type_name = "CustomError",
    .super = &ErrorBaseVt,
    .display = custom_error_display,
    .drop = nullptr,
};

failable failable_void(bool success) {
    if (success) {
        return ok;
    } else {
        return err("foobar");
    }
}

failable failable_custom_void(bool success) {
    if (success) {
        return ok;
    } else {
        return err(custom_error_new());
    }
}

test(failable_void) {
    try (failable_void(true)) test_ok;
    try (failable_void(false)) test_err (StringError, "foobar");
}

test(string_error_is_a_failable_error) {
    try (failable_void(false)) test_err (ErrorBase, "foobar");
}

test(can_catch_specific_error_type) {
    try (failable_void(false)) test_err (ErrorBase, "foobar");
}

failable bubble_errors(bool success) {
    try (failable_void(true)) bubble;
    try (failable_void(success)) bubble;
    return ok;
}

test(can_bubble_errors) {
    try (bubble_errors(true)) test_ok;
    try (bubble_errors(false)) test_err (StringError, "foobar");
}

test(ok_if) {
    try (ok_if(1 == 1)) test_ok;
    try (ok_if(1 == 2)) test_err (StringError, "1 == 2 failed");
}

test(err_d) {
    try (err_d(1, " + 1", c_sv(" = "), 0b10)) test_err (StringError, "1 + 1 = 2");
}

test(err_fmt) {
    try (err_fmt("%d, %d, %s", 3, 4, "hello")) test_err (StringError, "3, 4, hello");
}

failable cleanup_on_error(bool success, bool* cleaned_up) {
    try (failable_void(success)) cleanup {
        *cleaned_up = true;
    }
    return ok;
}

test(cleanup_called_on_error) {
    bool cleaned_up;

    cleaned_up = false;
    try (cleanup_on_error(true, &cleaned_up)) test_ok;
    test_false(cleaned_up);

    cleaned_up = false;
    try (cleanup_on_error(false, &cleaned_up)) test_err (StringError, "foobar");
    test_true(cleaned_up);
}

test(can_catch_errors) {
    bool err_flag;
    bool ok_flag;

    err_flag = false;
    try (failable_void(true)) if_err (e) {
        err_flag = true;
        test_cstr_eq(error_base_get_message(e), "foobar");
    }
    test_false(err_flag);

    err_flag = false;
    try (failable_void(false)) if_err (e) {
        err_flag = true;
        test_cstr_eq(error_base_get_message(e), "foobar");
    }
    test_true(err_flag);

    err_flag = false;
    ok_flag = false;
    try (failable_void(true)) if_ok {
        ok_flag = true;
    } if_err (e) {
        err_flag = true;
        test_cstr_eq(error_base_get_message(e), "foobar");
    }
    test_false(err_flag);
    test_true(ok_flag);

    err_flag = false;
    ok_flag = false;
    try (failable_void(false)) if_ok {
        ok_flag = true;
    } if_err (e) {
        err_flag = true;
        test_cstr_eq(error_base_get_message(e), "foobar");
    }
    test_true(err_flag);
    test_false(ok_flag);
}

test(performs_unconditional_action_in_both_cases) {
    bool did_either_way;
    bool err_flag;
    bool ok_flag;

    did_either_way = false;
    err_flag = false;
    ok_flag = false;
    try (failable_void(true)) unconditional {
        did_either_way = true;
    } if_ok {
        ok_flag = true;
    } if_err (e) {
        err_flag = true;
    }
    test_false(err_flag);
    test_true(ok_flag);
    test_true(did_either_way);

    did_either_way = false;
    err_flag = false;
    ok_flag = false;
    try (failable_void(false)) unconditional {
        did_either_way = true;
    } if_ok {
        ok_flag = true;
    } if_err (e) {
        err_flag = true;
    }
    test_true(err_flag);
    test_false(ok_flag);
    test_true(did_either_way);
}

static_failable unconditional_ok_cleanup(bool success, int* u, int* o, int* c) {
    try (int x, failable_void(success)) unconditional {
        x++; *u = x;
    } if_ok {
        x++; *o = x;
    } cleanup {
        x++; *c = x;
    }
    return ok;
}

test(unconditional_ok_cleanup) {
    int u, o, c;

    u = 0, o = 0, c = 0;
    try (unconditional_ok_cleanup(true, &u, &o, &c)) test_ok;
    test_int_eq(u, 1);
    test_int_eq(o, 2);
    test_int_eq(c, 0);

    u = 0, o = 0, c = 0;
    try (unconditional_ok_cleanup(false, &u, &o, &c)) test_err (ErrorBase, "foobar");
    test_int_eq(u, 1);
    test_int_eq(o, 0);
    test_int_eq(c, 2);
}

static_failable err_unconditional_ok_panic(bool success, int* u, int* o, int* e) {
    try (int x, failable_void(success)) if_err(StringError, er) {
        x++; *e = x;
    } unconditional {
        x++; *u = x;
    } if_ok {
        x++; *o = x;
    } or_panic;
    return ok;
}

test(err_unconditional_ok_panic) {
    int u, o, e;

    u = 0, o = 0, e = 0;
    try (err_unconditional_ok_panic(true, &u, &o, &e)) test_ok;
    test_int_eq(u, 1);
    test_int_eq(o, 2);
    test_int_eq(e, 0);

    u = 0, o = 0, e = 0;
    try (err_unconditional_ok_panic(false, &u, &o, &e)) test_ok;
    test_int_eq(u, 2);
    test_int_eq(o, 0);
    test_int_eq(e, 1);
}

test(can_catch_specific_error_types) {
    bool err_flag;

    err_flag = false;
    try (failable_void(false)) if_err (CustomError, e) {
        err_flag = true;
        test_cstr_eq(error_base_get_message(&e->error), "CUSTOM ERROR");
    } or_ignore;
    test_false(err_flag);

    err_flag = false;
    try (failable_custom_void(false)) if_err (CustomError, e) {
        err_flag = true;
        test_cstr_eq(error_base_get_message(&e->error), "CUSTOM ERROR");
        test_cstr_eq(error_base_get_message(current_error_base), "CUSTOM ERROR");
    } or_ignore;
    test_true(err_flag);
}

// A matching typed `if_err (Type, name)` consumes the error, so `bubble` after it should
// see "no error to propagate" and let the function return ok. The error must not be returned.
failable typed_if_err_then_bubble(bool success) {
    try (failable_void(success)) if_err (StringError, s) {
        // handle the StringError (it is destroyed at the end of this block)
        ignore s;
    } bubble; // a non-StringError would bubble; a matched StringError is already handled
    return ok;
}

test(typed_if_err_match_then_bubble_no_uaf) {
    // failable_void(false) yields a StringError, which the typed if_err catches and consumes,
    // so the function should logically return ok. With the bug, `bubble` returns the just-freed
    // error pointer (use-after-free + double free when test_ok handles it).
    try (typed_if_err_then_bubble(false)) test_ok;
}

// `cleanup` is "bubble with a block that runs first", so it only fires for an error that
// reaches it unhandled. A matched typed `if_err (StringError, s)` consumes the error, so the
// cleanup block must NOT run and the function must return ok.
failable typed_if_err_then_cleanup(bool success, bool* cleaned) {
    try (failable_void(success)) if_err (StringError, s) {
        ignore s;
    } cleanup {
        *cleaned = true;
    }
    return ok;
}

test(typed_if_err_match_then_cleanup_no_uaf) {
    bool cleaned = false;
    // The StringError is caught by the typed if_err, so the function should return ok and the
    // cleanup block should not run. With the bug the matched error is destroyed-but-not-nulled,
    // so cleanup misfires: it runs the block AND returns the freed error (use-after-free + double
    // free when test_ok handles it).
    try (typed_if_err_then_cleanup(false, &cleaned)) test_ok;
    test_false(cleaned);
}

test(can_destroy_error_in_if_err) {
    bool err_flag = false;
    try (failable_void(false)) if_err (e) {
        err_flag = true;
        current_error_destroy();
    };
    test_true(err_flag);
}

test(can_leave_if_err_block_after_destroying_error) {
    bool err_flag = false;
    try (failable_void(false)) if_err (e) {
        err_flag = true;
        current_error_destroy(); // otherwise memory leak
        goto label0;
    };
    label0:
    test_true(err_flag);
}

test(can_take_ownership_of_current_error) {
    ErrorBase* error = nullptr;
    try (failable_void(false)) if_err (e) {
        error = current_error_move();
    };
    test_nonnull(error);
    test_cstr_eq(error_base_get_message(error), "foobar");
    error_base_destroy(error);
}

test(err_macro_with_nullptr_is_still_error) {
    try (err((ErrorBase*)nullptr)) test_err (ErrorBase, "Error(nullptr)");
}

failable failable_with_return(bool success, int value, returns int) {
    if (success) {
        return ok(value + 1);
    } else {
        return err("foobar");
    }
}

test(failable_with_return) {
    try (int value, failable_with_return(true, 3, &value)) test_ok;
    test_int_eq(value, 4);

    try (failable_with_return(false, 10, &value)) test_err (StringError, "foobar");
}

test(or_panic) {
    test_capture {
        try (failable_void(true)) or_panic;
    }
    test_captured_eq("", "", 0);

    test_capture {
        try (failable_void(false)) or_panic;
    }
    test_str_eq(captured.out, "");
    test_regex_matches(csview_from(captured.err), ".*test_failable\\.c.*panic:.*foobar");
    test_true(captured.exit != 0);
}

test(or_log) {
    test_capture {
        try (failable_void(true)) or_log(error);
    }
    test_captured_eq("", "", 0);

    test_capture {
        try (failable_void(false)) or_log(error);
    }
    test_str_eq(captured.out, "");
    test_regex_matches(csview_from(captured.err), ".*test_failable\\.c.*error:.*foobar");
    test_true(captured.exit == 0);
}

test(or_ignore) {
    test_capture {
        try (failable_void(true)) or_ignore;
    }
    test_captured_eq("", "", 0);

    test_capture {
        try (failable_void(false)) or_ignore;
    }
    test_captured_eq("", "", 0);
}

test(try_collect_zero_errors) {
    FailableResult result = {0};
    try (failable_void(true)) or_collect_into (&result);
    try (failable_void(true)) or_collect_into (&result);
    try (result) test_ok;
}

test(try_collect_one_error) {
    FailableResult result = {0};
    try (failable_void(true)) or_collect_into (&result);
    try (failable_void(false)) or_collect_into (&result);
    try (result) test_err (StringError, "foobar");
}

test(try_collect_two_errors) {
    FailableResult result = {0};
    try (failable_void(true)) or_collect_into (&result);
    try (failable_void(false)) or_collect_into (&result);
    try (failable_custom_void(true)) or_collect_into (&result);
    try (failable_custom_void(false)) or_collect_into (&result);
    try (result) test_err (ErrorCollection, "[foobar, CUSTOM ERROR]");
}

test(try_collect_three_errors) {
    FailableResult result = {0};
    try (failable_void(false)) or_collect_into (&result);
    try (failable_void(true)) or_collect_into (&result);
    try (failable_custom_void(true)) or_collect_into (&result);
    try (failable_custom_void(false)) or_collect_into (&result);
    try (failable_void(false)) or_collect_into (&result);
    try (failable_void(true)) or_collect_into (&result);
    try (result) test_err (ErrorCollection, "[foobar, CUSTOM ERROR, foobar]");
}

test(try_collect_sub_collections) {
    FailableResult sub_result_a = {0};
    try (failable_void(false)) or_collect_into (&sub_result_a);
    try (failable_void(false)) or_collect_into (&sub_result_a);
    FailableResult sub_result_b = {0};
    try (failable_custom_void(false)) or_collect_into (&sub_result_b);
    try (failable_custom_void(false)) or_collect_into (&sub_result_b);
    FailableResult result = {0};
    try (sub_result_a) or_collect_into (&result);
    try (sub_result_b) or_collect_into (&result);
    try (result) test_err (ErrorCollection, "[[foobar, foobar], [CUSTOM ERROR, CUSTOM ERROR]]");
}

static_failable try_return_void(bool success) {
    try_return(failable_void(success));
}

static_failable try_return_value(bool success, returns int) {
    try_return(x, failable_with_return(success, 3, &x));
}

test(try_return) {
    try (try_return_void(true)) test_ok;
    try (try_return_void(false)) test_err (StringError, "foobar");
    try (int value, try_return_value(true, &value)) test_ok;
    test_int_eq(value, 4);
    try (try_return_value(false, &value)) test_err (StringError, "foobar");
}

// hmap has to undef and redef ok, which can cause compile-time problems
#define g_key int, int
#define g_val int, int
#include <cleat/generic/hmap.h>

static_failable return_void_after_hmap_included() {
    return ok;
}

static_failable return_value_after_hmap_included(returns int*) {
    return ok(nullptr);
}
