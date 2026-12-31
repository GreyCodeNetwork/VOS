#include <cleat/test.h>
#include <cleat/common_macros.h>
#include <cleat/log.h>
#include <cleat/display.h>
#include <stdio.h>
#include <string.h>

// This file was initially written by Opus 4.7 and has not been thoroughly human-reviewed

static cstr drain_tmp(FILE* f) {
    fflush(f);
    rewind(f);
    cstr result = cstr_null;
    char buf[4096];
    size_t n;
    while ((n = fread(buf, 1, sizeof(buf), f)) > 0) {
        cstr_append_sv(&result, (csview){.buf = buf, .size = (isize)n});
    }
    return result;
}

// Everything off, output to the given file. Tests opt features on as needed.
static LoggerConfig test_config(FILE* out) {
    return (LoggerConfig){
        .threshold = LOG_LEVEL_DEBUG,
        .valgrind_threshold = LOG_LEVEL_NEVER,
        .display_ctx = { .color = false, .multiline = false },
        .relative_timestamps = false,
        .absolute_timestamps = false,
        .file_line = false,
        .output_file = out,
        .func = default_logger,
    };
}

static bool contains(cstr const* s, const char* needle) {
    return strstr(cstr_str(s), needle) != nullptr;
}

test(log_writes_message_to_output_file) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    log_generic(&c, LOG_LEVEL_INFO, "the message body");
    cstr out = drain_tmp(f);
    test_true(contains(&out, "the message body"));
    cstr_drop(&out);
    fclose(f);
}

test(log_message_can_be_a_display_sequence) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    log_generic(&c, LOG_LEVEL_INFO, "answer=", (i32)42, " ok=", true);
    cstr out = drain_tmp(f);
    test_true(contains(&out, "answer=42 ok=true"));
    cstr_drop(&out);
    fclose(f);
}

test(log_can_be_empty) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    log_generic(&c, LOG_LEVEL_INFO);
    cstr out = drain_tmp(f);
    cstr_drop(&out);
    fclose(f);
}

test(log_threshold_filters_lower_levels) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    c.threshold = LOG_LEVEL_WARN;
    log_generic(&c, LOG_LEVEL_DEBUG, "DBG_BODY");
    log_generic(&c, LOG_LEVEL_INFO,  "INF_BODY");
    log_generic(&c, LOG_LEVEL_WARN,  "WRN_BODY");
    log_generic(&c, LOG_LEVEL_ERROR, "ERR_BODY");
    cstr out = drain_tmp(f);
    test_false(contains(&out, "DBG_BODY"));
    test_false(contains(&out, "INF_BODY"));
    test_true(contains(&out, "WRN_BODY"));
    test_true(contains(&out, "ERR_BODY"));
    cstr_drop(&out);
    fclose(f);
}

test(log_threshold_does_not_evaluate_message) {
    // log_generic must short-circuit on threshold so the message expressions aren't evaluated.
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    c.threshold = LOG_LEVEL_ERROR;
    int calls = 0;
    log_generic(&c, LOG_LEVEL_INFO,  (calls++, "no"));
    log_generic(&c, LOG_LEVEL_ERROR, (calls++, "yes"));
    test_int_eq(calls, 1);
    cstr out = drain_tmp(f);
    test_true(contains(&out, "yes"));
    cstr_drop(&out);
    fclose(f);
}

test(log_each_level_produces_output) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    log_generic(&c, LOG_LEVEL_DEBUG, "DBG_BODY");
    log_generic(&c, LOG_LEVEL_INFO,  "INF_BODY");
    log_generic(&c, LOG_LEVEL_WARN,  "WRN_BODY");
    log_generic(&c, LOG_LEVEL_ERROR, "ERR_BODY");
    cstr out = drain_tmp(f);
    test_true(contains(&out, "DBG_BODY"));
    test_true(contains(&out, "INF_BODY"));
    test_true(contains(&out, "WRN_BODY"));
    test_true(contains(&out, "ERR_BODY"));
    cstr_drop(&out);
    fclose(f);
}

test(log_invalid_level_does_not_crash) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    log_generic(&c, (LogLevel)99, "MSG_BODY");
    cstr out = drain_tmp(f);
    test_true(contains(&out, "MSG_BODY"));
    cstr_drop(&out);
    fclose(f);
}

test(log_color_off_omits_ansi_escapes) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    c.relative_timestamps = true;
    c.absolute_timestamps = true;
    c.file_line = true;
    log_generic(&c, LOG_LEVEL_ERROR, "boom");
    cstr out = drain_tmp(f);
    test_null(strchr(cstr_str(&out), '\x1b'));
    cstr_drop(&out);
    fclose(f);
}

test(log_color_on_includes_ansi_escapes) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    c.display_ctx.color = true;
    log_generic(&c, LOG_LEVEL_ERROR, "boom");
    cstr out = drain_tmp(f);
    test_nonnull(strchr(cstr_str(&out), '\x1b'));
    cstr_drop(&out);
    fclose(f);
}

test(log_file_line_off_omits_file) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    c.file_line = false;
    DisplayCtx d = display_sequence(c.display_ctx, "x");
    default_logger(&c, c_sv("UNIQUE_FILE_TAG.c"), 17, LOG_LEVEL_INFO, csview_null, d);
    cstr out = drain_tmp(f);
    test_false(contains(&out, "UNIQUE_FILE_TAG"));
    cstr_drop(&out);
    fclose(f);
}

test(log_file_line_on_includes_file_and_line) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    c.file_line = true;
    DisplayCtx d = display_sequence(c.display_ctx, "x");
    default_logger(&c, c_sv("UNIQUE_FILE_TAG.c"), 12345, LOG_LEVEL_INFO, csview_null, d);
    cstr out = drain_tmp(f);
    test_true(contains(&out, "UNIQUE_FILE_TAG"));
    test_true(contains(&out, "12345"));
    cstr_drop(&out);
    fclose(f);
}

test(log_null_label_uses_level_name) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    DisplayCtx d = display_sequence(c.display_ctx, "body");
    default_logger(&c, c_sv("file.c"), 1, LOG_LEVEL_FATAL, csview_null, d);
    cstr out = drain_tmp(f);
    test_true(contains(&out, "panic: body"));
    cstr_drop(&out);
    fclose(f);
}

test(log_empty_label_uses_level_name) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    DisplayCtx d = display_sequence(c.display_ctx, "body");
    default_logger(&c, c_sv("file.c"), 1, LOG_LEVEL_FATAL, c_sv(""), d);
    cstr out = drain_tmp(f);
    test_true(contains(&out, "panic: body"));
    cstr_drop(&out);
    fclose(f);
}

test(log_custom_label_overrides_level_name) {
    FILE* f = tmpfile();
    LoggerConfig c = test_config(f);
    DisplayCtx d = display_sequence(c.display_ctx, "body");
    default_logger(&c, c_sv("file.c"), 1, LOG_LEVEL_FATAL, c_sv("custom"), d);
    cstr out = drain_tmp(f);
    test_true(contains(&out, "custom: body"));
    cstr_drop(&out);
    fclose(f);
}

test(log_relative_timestamp_adds_content) {
    FILE* base_f = tmpfile();
    LoggerConfig base = test_config(base_f);
    log_generic(&base, LOG_LEVEL_INFO, "msg");
    cstr base_out = drain_tmp(base_f);

    FILE* ts_f = tmpfile();
    LoggerConfig ts = test_config(ts_f);
    ts.relative_timestamps = true;
    log_generic(&ts, LOG_LEVEL_INFO, "msg");
    cstr ts_out = drain_tmp(ts_f);

    test_true(cstr_size(&ts_out) > cstr_size(&base_out));
    cstr_drop(&base_out);
    cstr_drop(&ts_out);
    fclose(base_f);
    fclose(ts_f);
}

test(log_absolute_timestamp_adds_content) {
    FILE* base_f = tmpfile();
    LoggerConfig base = test_config(base_f);
    log_generic(&base, LOG_LEVEL_INFO, "msg");
    cstr base_out = drain_tmp(base_f);

    FILE* ts_f = tmpfile();
    LoggerConfig ts = test_config(ts_f);
    ts.absolute_timestamps = true;
    log_generic(&ts, LOG_LEVEL_INFO, "msg");
    cstr ts_out = drain_tmp(ts_f);

    test_true(cstr_size(&ts_out) > cstr_size(&base_out));
    cstr_drop(&base_out);
    cstr_drop(&ts_out);
    fclose(base_f);
    fclose(ts_f);
}

test(log_falls_back_to_stderr_when_output_file_null) {
    test_capture {
        LoggerConfig c = test_config(nullptr);
        log_generic(&c, LOG_LEVEL_INFO, "STDERR_TAG");
    }
    test_str_eq(captured.out, "");
    test_nonnull(strstr(captured.err, "STDERR_TAG"));
    test_int_eq(captured.exit, 0);
}
