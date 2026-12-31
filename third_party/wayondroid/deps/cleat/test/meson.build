project(
    'cleat',
    ['c'],
    version: '1.0.0',
    license: 'MIT',
    meson_version: '>=0.51.0',
    default_options: ['c_std=c2x', 'warning_level=3', 'werror=true'],
)

if get_option('buildtype').startswith('debug')
    add_project_arguments('-DINCLUDE_VALGRIND', language : 'c')
endif

subdir('root-symlink')

metaprogramming_header = custom_target(
    'metaprogramming_generated',
    output: 'metaprogramming_generated.txt', # Make meson happy
    input: files('../src/gen_metaprogramming.py'),
    command: [
        'sh', '-c',
        'python3 @INPUT@ >' +
            meson.source_root() +
            '/../include/cleat/metaprogramming_generated.h' +
            '&& touch metaprogramming_generated.txt'
    ],
    build_by_default: true,
)

executable(
    'tests',
    files(
        'test_string_helpers.c',
        'test_time_helpers.c',
        'test_log.c',
        'test_panic.c',
        'test_filesystem.c',
        'test_subproc.c',
        'test_display.c',
        'test_failable.c',
        'test_uri.c',
        'test_base64.c',
        'test_random.c',
        'test_seri_deserializer.c',
        'test_seri_value.c',
        'test_seri_json.c',
        'test_seri_pattern.c',
        'test_generic.c',
        'test_dynamic_tests.c',
        'test_docs.c',
    ),
    c_args: cleat_c_args,
    dependencies: [cleat_test_dep],
    link_args: '-lm',
)

executable(
    'json-tests',
    files(
        'json_test_suite.c',
    ),
    c_args: cleat_c_args,
    dependencies: [cleat_test_dep],
    link_args: '-lm',
)
