#include <cleat/test.h>
#include <cleat/common_macros.h>
#include <cleat/string_helpers.h>

test(cstr_into_owned_ptr) {
    cstr s = cstr_lit("sml0");
    test_false(cstr_is_long(&s));

    char* ptr = cstr_into_owned_ptr(s);
    test_str_eq(ptr, "sml0");
    s = cstr_null;
    test_str_eq(ptr, "sml0");
    s = cstr_lit("sml1");
    test_str_eq(ptr, "sml0");
    static const char* long_str = "this is a very long string yep quite long too long to fit in a cstr stack value that's for sure";
    s = cstr_from(long_str);
    test_true(cstr_is_long(&s));
    test_str_eq(ptr, "sml0");
    free(ptr);

    ptr = cstr_into_owned_ptr(s);
    test_str_eq(ptr, long_str);
    s = cstr_null;
    test_str_eq(ptr, long_str);
    free(ptr);
}

static cstr format_lines(const char* input) {
    cstr result = cstr_null;
    csview sv = csview_from(input);
    for_each (i, lines_sv, sv) {
        cstr_append_fmt(&result, "[%.*s]", c_SV(i));
    }
    return result;
}

test(for_each_lines_sv) {
    test_cstr_eq(format_lines("foo"), "[foo]");
    test_cstr_eq(format_lines("foo\n"), "[foo]");
    test_cstr_eq(format_lines("\nfoo"), "[][foo]");
    test_cstr_eq(format_lines("\nfoo\n"), "[][foo]");
    test_cstr_eq(format_lines("\nfoo\n\n\n"), "[][foo][][]");
    test_cstr_eq(format_lines("foo\nbar"), "[foo][bar]");
    test_cstr_eq(format_lines("\nfoo\nbar\n"), "[][foo][bar]");
    test_cstr_eq(format_lines("foo bar baz\r\nwibble\twobble\r\n"), "[foo bar baz][wibble\twobble]");
}

test(for_each_lines_cstr) {
    cstr result = cstr_null;
    cstr s = cstr_lit("foo bar baz\r\nwibble\twobble\r\n");
    for_each (i, lines_cstr, &s) {
        cstr_append_fmt(&result, "[%.*s]", c_SV(i));
    }
    cstr_drop(&s);
    test_cstr_eq(result, "[foo bar baz][wibble\twobble]");
}

test(lines_sv_no_overread_on_unterminated_view) {
    // A heap buffer that is NOT null-terminated, whose final line has no trailing '\n'.
    // lines_sv_next must not read buf[size]. The functional result is correct; the bug
    // is purely a one-byte out-of-bounds read that Valgrind flags.
    char* buf = malloc(5);
    memcpy(buf, "ab\ncd", 5);
    csview sv = csview_from_n(buf, 5);
    cstr result = cstr_null;
    for_each (i, lines_sv, sv) {
        cstr_append_fmt(&result, "[%.*s]", c_SV(i));
    }
    test_cstr_eq(result, "[ab][cd]");
    cstr_drop(&result);
    free(buf);
}

test(csview_trim_whitespace) {
    test_sv_eq(csview_trim_whitespace(c_sv(" foo")), "foo");
    test_sv_eq(csview_trim_whitespace(c_sv("foo ")), "foo");
    test_sv_eq(csview_trim_whitespace(c_sv(" foo ")), "foo");
    test_sv_eq(csview_trim_whitespace(c_sv("foo")), "foo");
    test_sv_eq(csview_trim_whitespace(c_sv("foo    bar")), "foo    bar");
    test_sv_eq(csview_trim_whitespace(c_sv("   foo bar\n baz  \n")), "foo bar\n baz");
    test_sv_eq(csview_trim_whitespace(c_sv("foo\r\n")), "foo");
    test_sv_eq(csview_trim_whitespace(c_sv("\r\nfoo\r\nbar")), "foo\r\nbar");
}

test(print_to_cstr_or_stderr) {
    cstr target = cstr_null;
    print_to_cstr_or_stderr(&target, "1 2 %d", 3);
    test_str_eq(cstr_str(&target), "1 2 3");
    print_to_cstr_or_stderr(&target, " - %s %s", "foo bar", "baz");
    test_str_eq(cstr_str(&target), "1 2 3 - foo bar baz");
    cstr_drop(&target);
    test_capture {
        print_to_cstr_or_stderr(nullptr, "1 2 %d", 3);
        print_to_cstr_or_stderr(nullptr, " - %s %s", "foo bar", "baz");
    }
    test_captured_eq("", "error: 1 2 3\nerror:  - foo bar baz\n", 0);
}
