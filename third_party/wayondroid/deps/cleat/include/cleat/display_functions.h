#pragma once

#include "display_minimal.h"
#include "types.h"

DisplayCtx fmt_display(DisplayCtx d, const char* fmt, ...) __attribute__((format (printf, 2, 3)));
DisplayCtx string_debug_display(csview sv, DisplayCtx d);
#define lit_display(s, d) sv_display(c_sv(s), d)

static inline DisplayCtx color_display(csview color_code, DisplayCtx d) {
    if (d.color) cstr_append_sv(&d.target, color_code);
    return d;
}

impl_display_class(cstr, cstr, static inline) {
    return string_debug_display(cstr_sv(me), d);
}

static inline DisplayCtx str_display     (char const* s, DisplayCtx d) { if (s) cstr_append(&d.target, s); return d; }
static inline DisplayCtx cstr_raw_display(char const* s, DisplayCtx d) { return string_debug_display(c_sv(s, c_strlen(s)), d); }
static inline DisplayCtx sv_display      (csview s, DisplayCtx d) { cstr_append_sv (&d.target, s); return d; }
static inline DisplayCtx i64_display     (i64    i, DisplayCtx d) { cstr_append_fmt(&d.target, "%zd", i); return d; }
static inline DisplayCtx u64_display     (u64    u, DisplayCtx d) { cstr_append_fmt(&d.target, "%zu", u); return d; }
static inline DisplayCtx i32_display     (i32    i, DisplayCtx d) { return i64_display(i, d); }
static inline DisplayCtx u32_display     (u32    u, DisplayCtx d) { return u64_display(u, d); }
static inline DisplayCtx double_display  (double f, DisplayCtx d) { cstr_append_fmt(&d.target,"%.12g",f); return d; }
static inline DisplayCtx void_ptr_display(void*  v, DisplayCtx d) { cstr_append_fmt(&d.target, "%p", v); return d; }

static inline DisplayCtx bool_display    (bool   b, DisplayCtx d) {
    cstr_append_sv(&d.target, b ? c_sv("true") : c_sv("false"));
    return d;
}

static inline DisplayCtx char_display    (char   c, DisplayCtx d) {
    cstr_append_sv(&d.target, (csview){.buf = &c, .size = 1});
    return d;
}

static inline DisplayCtx display_ctx_display(DisplayCtx me, DisplayCtx d) {
    sv_display(cstr_sv(&d.target), me);
    return me;
}

static inline DisplayCtx repeated_display(csview sv, u64 n, DisplayCtx d) {
    for (u64 i = 0; i < n; i++) d = sv_display(sv, d);
    return d;
}

#ifndef DISPLAY_INDENT
#define DISPLAY_INDENT c_sv("  ")
#endif

typedef struct NewlineStruct {
    const char* fallback;
} NewlineStruct;
static inline DisplayCtx newline_display(const char* fallback, DisplayCtx d) {
    if (d.multiline) {
        d = lit_display("\n", d);
        return repeated_display(DISPLAY_INDENT, d.indent, d);
    } else {
        return str_display(fallback, d);
    }
}
static inline DisplayCtx newline_struct_display(NewlineStruct me, DisplayCtx d) {
    return newline_display(me.fallback, d);
}

typedef struct DisplaySetConsume {
    bool drop_after_display;
} DisplaySetConsume;
static inline DisplayCtx display_set_consume_display(DisplaySetConsume me, DisplayCtx d) {
    d.drop_after_display = me.drop_after_display;
    return d;
}
#define consume_d(item) (DisplaySetConsume){true}, item, (DisplaySetConsume){false}
