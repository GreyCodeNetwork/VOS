#ifdef TEMPLATE_HAS_ITER
static inline NAMES_MEMBER(g_type, value)* NAMES_MEMBER(g_type, iter_deref)(NAMES_MEMBER(g_type, iter)* it) { \
    return it->ref;
}

#ifdef g_display
#include "../display_functions.h"

impl_display_class(NAMES_GET(NAMES_TYPE, g_type), NAMES_GET(NAMES_PREFIX, g_type), static inline) {
    d = lit_display(TEMPLATE_DISPLAY_OPEN, d);
    if (!NAMES_MEMBER(g_type, is_empty)(me)) {
        d.indent++;
        d = newline_display(nullptr, d);
        NAMES_MEMBER(g_type, iter) iter = NAMES_MEMBER(g_type, begin)(me);
        while (iter.ref) {

            #ifdef TEMPLATE_HAS_VAL
            d = NAMES_MEMBER(g_key, display)(iter.ref->first, d);
            d = lit_display(": ", d);
            d = NAMES_MEMBER(g_val, display)(iter.ref->second, d);
            #else
            d = NAMES_MEMBER(g_key, display)(*iter.ref, d);
            #endif

            NAMES_MEMBER(g_type, next)(&iter);
            if (!iter.ref) break;
            d = lit_display(",", d);
            d = newline_display(" ", d);
        }
        if (d.multiline) d = lit_display(",", d);
        d.indent--;
        d = newline_display(nullptr, d);
    }
    d = lit_display(TEMPLATE_DISPLAY_CLOSE, d);
    return d;
}

#endif

#endif

#undef g_no_clone
#undef g_declared
#undef g_header
#undef g_opt
#undef g_eq
#undef g_cmp
#undef g_hash
#undef g_type
#undef g_keyclass
#undef g_key
#undef g_keypro
#undef g_valclass
#undef g_val
#undef g_valpro
#undef g_include_key
#undef g_display
#undef NAMES_PREFIX
#undef TEMPLATE_PREFIX
#undef TEMPLATE_HAS_VAL
#undef TEMPLATE_HAS_ITER
#undef TEMPLATE_DISPLAY_OPEN
#undef TEMPLATE_DISPLAY_CLOSE
#undef NAMES_TYPE
#undef NAMES_GET
#undef NAMES_MEMBER_INTERNAL
#undef NAMES_MEMBER
#undef TEMPLATE_TYPE
#undef TEMPLATE_IS_UNION
