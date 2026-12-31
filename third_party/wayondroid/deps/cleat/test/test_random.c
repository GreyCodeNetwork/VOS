#include <cleat/test.h>
#include <cleat/random.h>
#include <cleat/failable.h>

test(random_seed) {
    u64 a, b;
    try (random_seed(&a)) test_ok;
    try (random_seed(&b)) test_ok;
    test_true(a);
    test_true(b);
    test_true(a != b);
}

test(fill_buffer_with_random_seeds) {
    u64 buffer[20];
    try (fill_buffer_with_random_seeds(buffer, sizeof(buffer))) test_ok;
    for (int i = 0; i < c_arraylen(buffer); i++) {
        test_true(buffer[i]);
        test_true(buffer[i] != buffer[(i + 1) % c_arraylen(buffer)]);
    }
}
