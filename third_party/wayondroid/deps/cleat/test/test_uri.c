#include <cleat/test.h>
#include <cleat/common_macros.h>
#include <cleat/uri.h>
#include <cleat/display.h>
#include <cleat/filesystem.h>
#include <cleat/failable.h>
#include <string.h>

// This file was initially written by Opus 4.7 and has not been thoroughly human-reviewed

static const csview tmp_dir = c_sv_const_init("/tmp/cleat-test-uri");

static void remove_tmpdir() {
    if (fs_exists(fs, tmp_dir)) {
        try (fs_remove(fs, tmp_dir, true)) or_panic;
    }
}

static cstr write_tmp_file(csview name, csview contents) {
    remove_tmpdir();
    try (fs_mkdir(fs, tmp_dir)) or_panic;
    cstr path = cstr_from_sv(tmp_dir);
    cstr_append_lit(&path, "/");
    cstr_append_sv(&path, name);
    try (fs_write_file(fs, cstr_sv(&path), contents)) or_panic;
    return path;
}

test(uri_encode_safe_chars_pass_through) {
    cstr out = cstr_null;
    uri_encode_append(c_sv(""), c_sv("abcXYZ012-_.~/:"), &out);
    test_cstr_eq(out, "abcXYZ012-_.~/:");
}

test(uri_encode_special_chars_percent_encoded) {
    cstr out = cstr_null;
    uri_encode_append(c_sv(""), c_sv(" ?#%&"), &out);
    test_cstr_eq(out, "%20%3F%23%25%26");
}

test(uri_encode_high_bit_chars_percent_encoded) {
    cstr out = cstr_null;
    uri_encode_append(c_sv(""), c_sv("\xC3\xA9"), &out);  // 'é' as UTF-8
    test_cstr_eq(out, "%C3%A9");
}

test(uri_encode_scheme_prepended_literally) {
    // Scheme is emitted as-is, without encoding (the caller is trusted to pass a safe scheme).
    cstr out = cstr_null;
    uri_encode_append(c_sv("file://"), c_sv("a"), &out);
    test_cstr_eq(out, "file://a");
}

test(uri_encode_appends_to_existing_target) {
    cstr out = cstr_from("prefix-");
    uri_encode_append(c_sv("x:"), c_sv("foo"), &out);
    test_cstr_eq(out, "prefix-x:foo");
}

test(uri_encode_empty_data_yields_just_scheme) {
    cstr out = cstr_null;
    uri_encode_append(c_sv("s:"), c_sv(""), &out);
    test_cstr_eq(out, "s:");
}

test(existing_file_uri_encodes_existing_file) {
    cstr path = write_tmp_file(c_sv("a.txt"), c_sv("x"));
    cstr out = cstr_null;
    try (existing_file_uri_encode_append(cstr_sv(&path), -1, &out)) test_ok;
    // Result should be the file:// scheme followed by the absolute path.
    test_true(strncmp(cstr_str(&out), "file://", 7) == 0);
    test_true(strstr(cstr_str(&out), "/cleat-test-uri/a.txt") != nullptr);
    cstr_drop(&out);
    cstr_drop(&path);
    remove_tmpdir();
}

test(existing_file_uri_omits_line_when_negative) {
    cstr path = write_tmp_file(c_sv("b.txt"), c_sv("x"));
    cstr out = cstr_null;
    try (existing_file_uri_encode_append(cstr_sv(&path), -1, &out)) test_ok;
    test_true(strstr(cstr_str(&out), ":") != nullptr); // "file://" still has a colon
    // But no ":-1" or trailing ":<digit>" suffix should appear.
    test_null(strstr(cstr_str(&out), ":-1"));
    test_true(cstr_str(&out)[cstr_size(&out) - 1] == 't'); // last char of "a.txt"
    cstr_drop(&out);
    cstr_drop(&path);
    remove_tmpdir();
}

test(existing_file_uri_appends_line_when_nonnegative) {
    cstr path = write_tmp_file(c_sv("c.txt"), c_sv("x"));
    cstr out = cstr_null;
    try (existing_file_uri_encode_append(cstr_sv(&path), 42, &out)) test_ok;
    test_true(strstr(cstr_str(&out), ":42") != nullptr);
    cstr_drop(&out);
    cstr_drop(&path);
    remove_tmpdir();
}

test(existing_file_uri_line_zero_is_appended) {
    // Boundary: 0 is non-negative so it should be appended.
    cstr path = write_tmp_file(c_sv("d.txt"), c_sv("x"));
    cstr out = cstr_null;
    try (existing_file_uri_encode_append(cstr_sv(&path), 0, &out)) test_ok;
    test_true(strstr(cstr_str(&out), ":0") != nullptr);
    cstr_drop(&out);
    cstr_drop(&path);
    remove_tmpdir();
}

test(existing_file_uri_errors_for_missing_file) {
    remove_tmpdir();
    cstr out = cstr_null;
    try (existing_file_uri_encode_append(c_sv("/tmp/cleat-test-uri/does-not-exist"), -1, &out))
        test_err (StringError, "could not find /tmp/cleat-test-uri/does-not-exist");
    // Target should remain untouched on error.
    test_int_eq(cstr_size(&out), 0);
    cstr_drop(&out);
}

test(existing_file_uri_appends_to_existing_target) {
    cstr path = write_tmp_file(c_sv("e.txt"), c_sv("x"));
    cstr out = cstr_from("PREFIX:");
    try (existing_file_uri_encode_append(cstr_sv(&path), -1, &out)) test_ok;
    test_true(strncmp(cstr_str(&out), "PREFIX:file://", 14) == 0);
    cstr_drop(&out);
    cstr_drop(&path);
    remove_tmpdir();
}

test(existing_file_uri_encodes_spaces_in_path) {
    cstr path = write_tmp_file(c_sv("has space.txt"), c_sv("x"));
    cstr out = cstr_null;
    try (existing_file_uri_encode_append(cstr_sv(&path), -1, &out)) test_ok;
    test_true(strstr(cstr_str(&out), "has%20space.txt") != nullptr);
    test_null(strstr(cstr_str(&out), "has space.txt"));
    cstr_drop(&out);
    cstr_drop(&path);
    remove_tmpdir();
}

test(terminal_link_emits_text_and_uri) {
    cstr out = cstr_d(
        terminal_link_begin_uri,
        "https://example.test/",
        terminal_link_uri_to_text,
        "click me",
        terminal_link_end_text
    );
    test_cstr_eq(out, "\x1b]8;;https://example.test/\x1b\\click me\x1b]8;;\x1b\\");
}
