#pragma once

#include "cleat.h"
#include <cleat/seri/serializer.h>
#include <cleat/seri/deserializer.h>
#include <cleat/seri/value.h>
#include <cleat/seri/pattern.h>

#undef DISPLAYABLES
#define DISPLAYABLES \
    CORE_DISPLAYABLES, \
    SeriValue:    seri_value_display, \
    SeriToken:    seri_token_display, \
    VecSeriToken: vec_seri_token_display

typedef struct TokenVecSerializer {
    SeriSerializer ser;
    SeriTokenState state;
    VecSeriToken* buf;
} TokenVecSerializer;

static inline void token_vec_serializer_drop(TokenVecSerializer* me) {
    seri_token_state_drop(&my state);
}

static_failable token_vec_serializer_serialize(SeriSerializer* ser, SeriToken token) {
    auto me = c_container_of(ser, TokenVecSerializer, ser);
    vec_seri_token_push(my buf, token);
    return seri_token_state_next(&my state, token.tag);
}

static TokenVecSerializer token_vec_serializer_make(VecSeriToken* buf) {
    return (TokenVecSerializer){
        .ser.serialize = token_vec_serializer_serialize,
        .state.valid_key_tags = 0xFFFFFFFF,
        .buf = buf,
    };
}

typedef struct TokenVecDeserializer {
    SeriDeserializer de;
    VecSeriToken const* buf;
    i64 pos;
} TokenVecDeserializer;

static inline void token_vec_deserializer_drop(TokenVecDeserializer* me) {
    seri_deserializer_drop(&my de);
}

static_failable token_vec_deserializer_deserialize(SeriDeserializer* de, returns SeriToken) {
    auto me = c_container_of(de, TokenVecDeserializer, de);
    if (my pos < vec_seri_token_size(my buf)) {
        return ok(seri_token_clone(*vec_seri_token_at(my buf, my pos++)));
    } else {
        return ok(seri_token_make(SERI_TOKEN_EOF));
    }
}

static TokenVecDeserializer token_vec_deserializer_make(VecSeriToken const* buf) {
    return (TokenVecDeserializer){
        .de.deserialize = token_vec_deserializer_deserialize,
        .de.state.valid_key_tags = 0xFFFFFFFF,
        .buf = buf,
    };
}
