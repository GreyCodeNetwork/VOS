#include <cleat/test.h>
#include <cleat/filesystem.h>
#include <cleat/string_helpers.h>
#include <cleat/common_macros.h>
#include <cleat/failable.h>

static cstr vec_cstr_sort_join(VecCStr list) {
    vec_cstr_sort(&list);
    cstr ret = cstr_null;
    cstr_join(&ret, "", list);
    vec_cstr_drop(&list);
    return ret;
}

static const csview tmp_dir = c_sv_const_init("/tmp/cleat-test");

static void remove_tmpdir() {
    if (fs_exists(fs, tmp_dir)) {
        try (fs_remove(fs, tmp_dir, true)) or_panic;
    }
}

static void enter_tmpdir() {
    remove_tmpdir();
    try (fs_mkdir(fs, tmp_dir)) or_panic;
    try (fs_change_cwd(fs, tmp_dir)) or_panic;
}

#define fs_test(name) \
    static void fs_test_##name(TestCtx* test_ctx, Fs const* fs); \
    test(real_fs_##name) { \
        cstr cwd; \
        try (fs_get_cwd(fs, &cwd)) or_panic; \
        enter_tmpdir(); \
        fs_test_##name(test_ctx, fs); \
        try (fs_change_cwd(fs, cstr_sv(&cwd))) or_panic; \
        cstr_drop(&cwd); \
        remove_tmpdir(); \
    } \
    static void fs_test_##name([[maybe_unused]] TestCtx* test_ctx, Fs const* fs)

fs_test(read_written_files) {
    try (fs_write_file(fs, c_sv("hello.txt"), c_sv("Hello World!"))) test_ok;
    try (fs_write_file(fs, c_sv("beep.txt"), c_sv("Beep\nBoop\n"))) test_ok;
    try (cstr beep, fs_read_file(fs, c_sv("beep.txt"), &beep)) test_ok;
    test_cstr_eq(beep, "Beep\nBoop\n");
    try (cstr hello, fs_read_file(fs, c_sv("hello.txt"), &hello)) test_ok;
    test_cstr_eq(hello, "Hello World!");
    c_drop(cstr, &beep, &hello);
}

fs_test(read_system_files) {
    try (cstr a, fs_read_file(fs, c_sv("/sys/devices/system/cpu/online"), &a)) test_ok;
    test_true(cstr_size(&a) != 0);
    try (cstr b, fs_read_file(fs, c_sv("/proc/version"), &b)) test_ok;
    test_true(cstr_size(&b) != 0);
    c_drop(cstr, &a, &b);
}

fs_test(read_large_virtual_file) {
    // procfs/sysfs files report a stat/seek size that does not match their
    // readable content (often 0), so reading must stream until EOF rather than
    // trusting the reported size. /proc/cpuinfo is comfortably larger than the
    // initial read buffer, exercising the buffer-growth path across multiple
    // reads.
    try (cstr a, fs_read_file(fs, c_sv("/proc/cpuinfo"), &a)) test_ok;
    test_true(cstr_size(&a) > 4096);
    c_drop(cstr, &a);
}

fs_test(read_empty_file) {
    try (fs_write_file(fs, c_sv("empty.txt"), c_sv(""))) test_ok;
    try (cstr a, fs_read_file(fs, c_sv("empty.txt"), &a)) test_ok;
    test_true(cstr_size(&a) == 0);
    c_drop(cstr, &a);
}

fs_test(list_created_directory) {
    try (fs_mkdir(fs, c_sv("foo"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/bar"), c_sv("a"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/baz"), c_sv("b"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/wibble"), c_sv("c"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/wobble"), c_sv("d"))) test_ok;

    VecCStr listing = vec_cstr_init();
    for_each (item, fs_listdir, fs, c_sv("foo")) {
        vec_cstr_push(
            &listing,
            cstr_from_fmt("[%.*s|%.*s|%.*s]", c_SV(item.dir), c_SV(item.name), c_SV(item.path))
        );
    }

    test_cstr_eq(vec_cstr_sort_join(listing),
        "[foo|bar|foo/bar]"
        "[foo|baz|foo/baz]"
        "[foo|wibble|foo/wibble]"
        "[foo|wobble|foo/wobble]"
    );
}

fs_test(list_created_directory_sorted) {
    try (fs_mkdir(fs, c_sv("foo"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/wibble"), c_sv("c"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/wobble"), c_sv("d"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/bar"), c_sv("a"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/baz"), c_sv("b"))) test_ok;

    VecCStr listing = vec_cstr_init();
    for_each (item, fs_listdir_sorted, fs, c_sv("foo")) {
        vec_cstr_push(
            &listing,
            cstr_from_fmt("[%.*s|%.*s|%.*s]", c_SV(item.dir), c_SV(item.name), c_SV(item.path))
        );
    }

    cstr joined = cstr_null;
    cstr_join(&joined, "", listing);
    vec_cstr_drop(&listing);

    test_cstr_eq(joined,
        "[foo|bar|foo/bar]"
        "[foo|baz|foo/baz]"
        "[foo|wibble|foo/wibble]"
        "[foo|wobble|foo/wobble]"
    );
}

fs_test(listdir_sorted_long_dirname_no_leak) {
    // The sorted-listdir iterator stores the directory path in a cstr but never drops it.
    // A directory name longer than the cstr SSO buffer (~22 chars) forces a heap allocation,
    // which Valgrind then reports as leaked.
    csview dir = c_sv("a_directory_with_a_long_name");
    try (fs_mkdir(fs, dir)) test_ok;
    try (fs_write_file(fs, c_sv("a_directory_with_a_long_name/x"), c_sv("1"))) test_ok;
    try (fs_write_file(fs, c_sv("a_directory_with_a_long_name/y"), c_sv("2"))) test_ok;

    VecCStr listing = vec_cstr_init();
    for_each (item, fs_listdir_sorted, fs, dir) {
        vec_cstr_push(&listing, cstr_from_sv(item.name));
    }
    vec_cstr_drop(&listing);
}

fs_test(break_from_listdir_early) {
    try (fs_mkdir(fs, c_sv("foo"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/bar"), c_sv("a"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/baz"), c_sv("b"))) test_ok;

    for_each (i, fs_listdir, fs, c_sv("foo")) {
        ignore i;
        fs_listdir_iter_drop(&i_iter);
        break;
    }
}

fs_test(remove_created_files) {
    try (fs_write_file(fs, c_sv("foo"), c_sv("a"))) test_ok;
    try (fs_write_file(fs, c_sv("bar"), c_sv("b"))) test_ok;
    test_true(fs_exists(fs, c_sv("foo")));
    test_true(fs_exists(fs, c_sv("bar")));

    try (fs_remove(fs, c_sv("foo"), false)) test_ok;
    try (fs_remove(fs, c_sv("bar"), true)) test_ok;
    test_false(fs_exists(fs, c_sv("foo")));
    test_false(fs_exists(fs, c_sv("bar")));

    try (fs_remove(fs, c_sv("foo"), true)) test_err (ErrorBase, "foo: removing: No such file or directory");
    try (fs_remove(fs, c_sv("baz"), false)) test_err (ErrorBase, "baz: removing: No such file or directory");
}

fs_test(remove_created_directory) {
    try (fs_mkdir(fs, c_sv("foo"))) test_ok;
    try (fs_mkdir(fs, c_sv("bar"))) test_ok;
    try (fs_write_file(fs, c_sv("bar/wibble"), c_sv("a"))) test_ok;
    try (fs_write_file(fs, c_sv("bar/wobble"), c_sv("b"))) test_ok;
    test_true(fs_exists(fs, c_sv("foo")));
    test_true(fs_exists(fs, c_sv("bar")));

    try (fs_remove(fs, c_sv("foo"), false)) test_ok;
    test_false(fs_exists(fs, c_sv("foo")));

    try (fs_remove(fs, c_sv("bar"), false)) test_err (ErrorBase, "bar: removing: Directory not empty");
    test_true(fs_exists(fs, c_sv("bar")));
    test_true(fs_exists(fs, c_sv("bar/wibble")));
    test_true(fs_exists(fs, c_sv("bar/wobble")));

    try (fs_remove(fs, c_sv("bar"), true)) test_ok;
    test_false(fs_exists(fs, c_sv("bar")));
    test_false(fs_exists(fs, c_sv("bar/wibble")));
    test_false(fs_exists(fs, c_sv("bar/wobble")));
}

fs_test(info_about_items) {
    try (fs_mkdir(fs, c_sv("foo"))) test_ok;
    try (fs_write_file(fs, c_sv("foo/bar"), c_sv("a"))) test_ok;

    test_true(fs_exists(fs, c_sv("foo")));
    test_false(fs_is_reg_file(fs, c_sv("foo")));
    test_true(fs_is_directory(fs, c_sv("foo")));

    test_true(fs_exists(fs, c_sv("foo/bar")));
    test_true(fs_is_reg_file(fs, c_sv("foo/bar")));
    test_false(fs_is_directory(fs, c_sv("foo/bar")));
}

test(file_extension_of) {
    test_sv_eq(file_extension_of(c_sv("foo/bar.txt")), "txt");
    test_sv_eq(file_extension_of(c_sv("/bar.txt")), "txt");
    test_sv_eq(file_extension_of(c_sv("bar.c")), "c");
    test_sv_eq(file_extension_of(c_sv("foo/bar")), "");
    test_sv_eq(file_extension_of(c_sv("bar")), "");
    test_sv_eq(file_extension_of(c_sv(".bar")), "");
    test_sv_eq(file_extension_of(c_sv("foo/.bar")), "");
    test_sv_eq(file_extension_of(c_sv("foo/.")), "");
    test_sv_eq(file_extension_of(c_sv(".")), "");
    test_sv_eq(file_extension_of(c_sv("x.bar")), "bar");
    test_sv_eq(file_extension_of(c_sv("foo.abc/bar")), "");
    test_sv_eq(file_extension_of(c_sv("foo.abc/bar.png")), "png");
}

test(basename_of) {
    test_sv_eq(basename_of(c_sv("foo/bar.txt")), "bar.txt");
    test_sv_eq(basename_of(c_sv("/bar.txt")), "bar.txt");
    test_sv_eq(basename_of(c_sv("foo/")), "foo");
    test_sv_eq(basename_of(c_sv("/foo/bar/")), "bar");
    test_sv_eq(basename_of(c_sv("/")), "");
    test_sv_eq(basename_of(c_sv("")), "");
}

test(dirname_of) {
    test_sv_eq(dirname_of(c_sv("foo/bar.txt")), "foo/");
    test_sv_eq(dirname_of(c_sv("/bar.txt")), "/");
    test_sv_eq(dirname_of(c_sv("foo")), ".");
    test_sv_eq(dirname_of(c_sv("foo/")), ".");
    test_sv_eq(dirname_of(c_sv("foo/bar/baz")), "foo/bar/");
    test_sv_eq(dirname_of(c_sv("/foo/bar/baz")), "/foo/bar/");
}

test(absolute_path_of) {
    test_cstr_eq(absolute_path_of(c_sv("/foo"), c_sv("bar/baz")), "/foo/bar/baz");
    test_cstr_eq(absolute_path_of(c_sv("/foo"), c_sv("/bar/baz")), "/bar/baz");
    test_cstr_eq(absolute_path_of(c_sv("/"), c_sv("bar/baz")), "/bar/baz");
    test_cstr_eq(absolute_path_of(c_sv("/foo/bar"), c_sv("../baz")), "/foo/baz");
    test_cstr_eq(absolute_path_of(c_sv("/foo/bar"), c_sv("../.")), "/foo");
}

test(relative_path_of) {
    test_cstr_eq(relative_path_of(c_sv("/foo"), c_sv("/foo/bar")), "bar");
    test_cstr_eq(relative_path_of(c_sv("/foo"), c_sv("/foo/bar/")), "bar");
    test_cstr_eq(relative_path_of(c_sv("/foo"), c_sv("bar")), "bar");
    test_cstr_eq(relative_path_of(c_sv("/foo/bar"), c_sv("../baz")), "../baz");
    test_cstr_eq(relative_path_of(c_sv("/foo/bar"), c_sv("/foo/baz")), "../baz");
}
