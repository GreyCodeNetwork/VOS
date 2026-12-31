#include <cleat/test.h>
#include <cleat/common_macros.h>
#include <cleat/time_helpers.h>
#include <cleat/display.h>
#include <math.h>
#include <string.h>
#include <time.h>

// This file was initially written by Opus 4.7 and has not been thoroughly human-reviewed

static struct tm fixed_utc(time_t epoch) {
    struct tm result;
    gmtime_r(&epoch, &result);
    return result;
}

test(sleep_for_and_time_functions_agree) {
    const double sleep_secs = 0.05;

    double t0 = time_since_start();
    i64 ms0 = milliseconds_since_start();
    sleep_for(sleep_secs);
    double t1 = time_since_start();
    i64 ms1 = milliseconds_since_start();

    double t_delta = t1 - t0;
    double ms_delta = (double)(ms1 - ms0) / 1000.0;

    // Both clocks should have advanced at least as much as we slept, and not absurdly more.
    test_true(t_delta >= sleep_secs * 0.9);
    test_true(ms_delta >= sleep_secs * 0.9);
    test_true(t_delta < 1.0);
    // The two clocks should agree with each other.
    test_true(fabs(t_delta - ms_delta) < 0.01);
}

test(time_tm_display_iso8601) {
    struct tm utc = fixed_utc(1234567890); // 2009-02-13T23:31:30Z
    cstr result = display_into_cstr(time_tm_display(ISO8601_UTC_FORMAT, &utc, DEFAULT_DISPLAY));
    test_cstr_eq(result, "2009-02-13T23:31:30Z");
}

test(time_tm_display_appends_to_existing) {
    struct tm utc = fixed_utc(0);
    DisplayCtx d = DEFAULT_DISPLAY;
    d = lit_display("[", d);
    d = time_tm_display("%Y-%m-%d", &utc, d);
    d = lit_display("]", d);
    cstr result = display_into_cstr(d);
    test_cstr_eq(result, "[1970-01-01]");
}

test(time_tm_display_long_format_grows_buffer) {
    // 4000 bytes of literal text - far bigger than the initial 64-byte reserve, so the grow-and-retry
    // path runs a couple of times before strftime succeeds.
    enum { LEN = 4000 };
    char format[LEN + 1];
    memset(format, 'x', LEN);
    format[LEN] = '\0';
    struct tm utc = fixed_utc(0);
    cstr result = display_into_cstr(time_tm_display(format, &utc, DEFAULT_DISPLAY));
    test_int_eq(cstr_size(&result), LEN);
    test_true(cstr_str(&result)[0] == 'x');
    test_true(cstr_str(&result)[LEN - 1] == 'x');
    test_true(cstr_str(&result)[LEN] == '\0');
    cstr_drop(&result);
}

test(time_tm_display_empty_format_yields_error) {
    // strftime returns 0 both for "buffer too small" and "format produced no output", so an empty
    // format hits the failure path and reports "[time format error]". Documenting the quirk.
    struct tm utc = fixed_utc(0);
    cstr result = display_into_cstr(time_tm_display("", &utc, DEFAULT_DISPLAY));
    test_cstr_eq(result, "[time format error]");
}
