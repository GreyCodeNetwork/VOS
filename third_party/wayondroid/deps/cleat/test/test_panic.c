#include <cleat/test.h>
#include <cleat/log.h>
#include <stdio.h>

test(panic) {
    test_capture {
        panic("oh no :(");
    }
    test_str_eq(captured.out, "");
    test_regex_matches(csview_from(captured.err), ".*test_panic\\.c.*panic:.*oh no :\\(\n$");
    test_true(captured.exit != 0);
}

test(panic_d) {
    test_capture {
        panic("oh no ", 500);
    }
    test_str_eq(captured.out, "");
    test_regex_matches(csview_from(captured.err), ".*test_panic\\.c.*panic:.*oh no 500\n$");
    test_true(captured.exit != 0);
}

test(panic_if) {
    test_capture {
        panic_if(true, "oh no ", ":(");
    }
    test_str_eq(captured.out, "");
    test_regex_matches(csview_from(captured.err), ".*test_panic\\.c.*panic:.*oh no :\\(\n$");
    test_true(captured.exit != 0);
    test_capture {
        int x = 0;
        panic_if(false, "x: ", x = 7);
        printf("x: %d\n", x);
    }
    test_captured_eq("x: 0\n", "", 0);
}

test(check) {
    test_capture {
        check(true);
        printf("good\n");
    }
    test_captured_eq("good\n", "", 0);
    test_capture {
        check(false);
        printf("we never get here\n");
    }
    test_str_eq(captured.out, "");
    test_regex_matches(csview_from(captured.err), ".*test_panic\\.c.*check failed:.*false\n$");
    test_true(captured.exit != 0);
}

test(impossible) {
    test_capture {
        impossible;
        printf("we never get here\n");
    }
    test_str_eq(captured.out, "");
    test_regex_matches(csview_from(captured.err), ".*test_panic\\.c.*:.*impossible \\\\x_x/.*\n$");
    test_true(captured.exit != 0);
}
