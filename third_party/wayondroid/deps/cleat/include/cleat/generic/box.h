#define TEMPLATE_TYPE Box
#define TEMPLATE_PREFIX box_

#include "before.h"
#include "stc/box.h"

#ifdef g_display
#include "../display_minimal.h"

impl_display_class(NAMES_GET(NAMES_TYPE, g_type), NAMES_GET(NAMES_PREFIX, g_type), static inline) {
    d = lit_display("-> ", d);
    d = NAMES_MEMBER(g_key, display)(*me->get, d);
    return d;
}
#undef g_display
#endif

#include "after.h"
