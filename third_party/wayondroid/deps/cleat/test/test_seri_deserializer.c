#include "cleat/test.h"
#include "seri_token_vec.h"

#define test_deserialize_token(de, exp) do { \
    SeriToken actual, expected = exp; \
    try (deserialize_token(de, &actual)) if_ok { \
        if (seri_token_cmp(&actual, &expected) != 0) { \
            test_fail_strings(cstr_lit("incorrect token desserialized"), cstr_d(expected), cstr_d(actual)); \
        } \
    } test_ok; \
    seri_token_drop(&expected); \
    seri_token_drop(&actual); \
} while (0)

test(deserializer_single_checkpoint) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_INT, .i = 4),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_VEC));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 1));
    SeriCheckpoint cp1 = seri_deserializer_checkpoint(&de.de);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 2));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 3));
    seri_deserializer_restore(&de.de, cp1);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 2));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 3));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 4));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_END_CONTAINER));
    token_vec_deserializer_drop(&de);
    vec_seri_token_drop(&tokens);
}

test(deserializer_multi_checkpoints) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_INT, .i = 4),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    SeriCheckpoint cp1 = seri_deserializer_checkpoint(&de.de);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_VEC));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 1));
    SeriCheckpoint cp2 = seri_deserializer_checkpoint(&de.de);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 2));
    seri_deserializer_restore(&de.de, cp1);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_VEC));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 1));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 2));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 3));
    seri_deserializer_dismiss(&de.de, cp1);
    seri_deserializer_restore(&de.de, cp2);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 2));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 3));
    SeriCheckpoint cp3 = seri_deserializer_checkpoint(&de.de);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 4));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_END_CONTAINER));
    seri_deserializer_restore(&de.de, cp3);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 4));
    seri_deserializer_restore(&de.de, cp2);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 2));
    seri_deserializer_dismiss(&de.de, cp2);
    seri_deserializer_dismiss(&de.de, cp3);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 3));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 4));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_END_CONTAINER));
    token_vec_deserializer_drop(&de);
    vec_seri_token_drop(&tokens);
}

test(deserializer_skip_value) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VEC),
        seri_token_make(SERI_TOKEN_INT, .i = 1),
        seri_token_make(SERI_TOKEN_INT, .i = 2),
        seri_token_make(SERI_TOKEN_INT, .i = 3),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_VEC));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 1));
    try (seri_deserializer_skip_item(&de.de)) test_ok;
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 3));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_END_CONTAINER));
    token_vec_deserializer_drop(&de);
    vec_seri_token_drop(&tokens);
}

test(deserializer_skip_container) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
                seri_token_make(SERI_TOKEN_MAP),
                seri_token_make(SERI_TOKEN_END_CONTAINER),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_INT, .i = 4),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_VEC));
    try (seri_deserializer_skip_item(&de.de)) test_ok;
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 4));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_END_CONTAINER));
    token_vec_deserializer_drop(&de);
    vec_seri_token_drop(&tokens);
}

test(string_to_number_trailing_e_no_overread) {
    // seri_string_to_double documents "Does not access string beyond end". With a number
    // that ends in 'e'/'E' as the final byte, the exponent parser reads *(buf + size).
    // Use a non-null-terminated heap buffer so the over-read is a real OOB access.
    char* buf = malloc(2);
    buf[0] = '1';
    buf[1] = 'e';
    SeriToken tok;
    const char* res = seri_string_to_number(csview_from_n(buf, 2), false, false, &tok);
    // "1e" is not a valid complete number, so parsing should stop at the 'e' (res == buf+1),
    // and crucially must not have read buf[2].
    test_true(res == buf + 1);
    free(buf);
}

test(checkpoint_replay_cstr_no_double_free) {
    // A long string so the cstr is heap-allocated (an SSO string would not expose the bug).
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_CSTR, .s = cstr_lit("this is a long heap allocated string value!!")),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);

    // Take a checkpoint, read the CSTR (stored owning in the replay buffer), then
    // restore + dismiss so checkpoint_count returns to 0 with the buffer not yet reset.
    SeriCheckpoint cp = seri_deserializer_checkpoint(&de.de);
    SeriToken t1;
    try (deserialize_token(&de.de, &t1)) test_ok;
    seri_token_drop(&t1); // borrowed view, no-op

    seri_deserializer_restore(&de.de, cp);
    seri_deserializer_dismiss(&de.de, cp);

    // Replay the stored CSTR with checkpoint_count == 0: the token is moved out by a struct
    // copy and the replay buffer is then resized to 0, freeing the very buffer the caller now
    // holds. The caller correctly owns this token and drops it once -> double free.
    SeriToken t2;
    try (deserialize_token(&de.de, &t2)) test_ok;
    seri_token_drop(&t2);

    token_vec_deserializer_drop(&de);
    vec_seri_token_drop(&tokens);
}

test(deserializer_skip_to_end_of_container) {
    VecSeriToken tokens = c_init(vec_seri_token, {
        seri_token_make(SERI_TOKEN_VEC),
            seri_token_make(SERI_TOKEN_VEC),
                seri_token_make(SERI_TOKEN_INT, .i = 1),
                seri_token_make(SERI_TOKEN_INT, .i = 2),
                seri_token_make(SERI_TOKEN_MAP),
                    seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("foo")),
                    seri_token_make(SERI_TOKEN_CSVIEW, .sv = c_sv("bar")),
                seri_token_make(SERI_TOKEN_END_CONTAINER),
                seri_token_make(SERI_TOKEN_INT, .i = 3),
                seri_token_make(SERI_TOKEN_INT, .i = 4),
            seri_token_make(SERI_TOKEN_END_CONTAINER),
        seri_token_make(SERI_TOKEN_INT, .i = 4),
        seri_token_make(SERI_TOKEN_END_CONTAINER),
    });
    TokenVecDeserializer de = token_vec_deserializer_make(&tokens);
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_VEC));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_VEC));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 1));
    try (seri_deserializer_skip_to_container_end(&de.de)) test_ok;
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_END_CONTAINER));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_INT, .i = 4));
    test_deserialize_token(&de.de, seri_token_make(SERI_TOKEN_END_CONTAINER));
    token_vec_deserializer_drop(&de);
    vec_seri_token_drop(&tokens);
}
