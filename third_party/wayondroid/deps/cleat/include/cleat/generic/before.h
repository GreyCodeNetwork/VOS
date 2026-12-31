#include "stc/common.h"

#define NAMES_TYPE(a, b) a
#define NAMES_PREFIX(a, b) b
#define NAMES_GET(macro, ...) macro(__VA_ARGS__)
#define NAMES_MEMBER_INTERNAL(type, prefix, member) prefix##_##member
#define NAMES_MEMBER(...) NAMES_MEMBER_INTERNAL(__VA_ARGS__)

#ifdef g_no_clone
    #define i_no_clone
#endif

#ifdef g_declared
    #define i_declared
#endif

#ifdef g_header
    #define i_header
#endif

#ifdef g_eq
    #define i_eq g_eq
#endif

#ifdef g_cmp
    #define i_cmp g_cmp
#endif

#ifdef g_hash
    #define i_hash g_hash
#endif

#ifdef g_implement
    #define i_implement
#endif

#ifdef g_opt
    #define i_opt g_opt
#endif

#ifdef g_keyclass
    #define i_keydrop c_JOIN(NAMES_GET(NAMES_PREFIX, g_keyclass), _drop)

    #ifndef i_no_clone
        #define i_keyclone c_JOIN(NAMES_GET(NAMES_PREFIX, g_keyclass), _clone)
    #endif

    #define g_key g_keyclass
#endif
#ifdef g_key
    #undef i_key
    #define i_key NAMES_GET(NAMES_TYPE, g_key)
#elifdef g_keypro
    #define i_keypro NAMES_GET(NAMES_PREFIX, g_keypro)
    #define g_key g_keypro
#else
    #error You must specify g_key, g_keyclass or g_keypro
    // Prevent massive error messages
    #define g_key ,
#endif

#ifdef g_valclass
    #define i_valdrop c_JOIN(NAMES_GET(NAMES_PREFIX, g_valclass), _drop)

    #ifndef i_no_clone
        #define i_valclone c_JOIN(NAMES_GET(NAMES_PREFIX, g_valclass), _clone)
    #endif

    #define g_val g_valclass
#endif
#ifdef g_val
    #undef i_val
    #define i_val NAMES_GET(NAMES_TYPE, g_val)
#elifdef g_valpro
    #define i_valpro NAMES_GET(NAMES_PREFIX, g_valpro)
    #define g_val g_valpro
#elifdef TEMPLATE_HAS_VAL
    #error You must specify g_val, g_valclass, or g_valpro
    // Prevent massive error messages
    #define g_val ,
#endif

#ifdef i_type
    #error i_type cannot be used with the cleat generic wrapper. use g_type Foo, foo instead
#endif

#ifndef g_type
    #ifdef TEMPLATE_HAS_VAL
        #ifdef g_include_key
            #define g_type \
                c_JOIN(TEMPLATE_TYPE, c_JOIN(NAMES_GET(NAMES_TYPE, g_key), NAMES_GET(NAMES_TYPE, g_val))), \
                c_JOIN(TEMPLATE_PREFIX, c_JOIN(NAMES_GET(NAMES_PREFIX, g_key), c_JOIN(_, NAMES_GET(NAMES_PREFIX, g_val))))
        #else
            #define g_type \
                c_JOIN(TEMPLATE_TYPE, NAMES_GET(NAMES_TYPE, g_val)), \
                c_JOIN(TEMPLATE_PREFIX, NAMES_GET(NAMES_PREFIX, g_val))
        #endif
    #else
        #define g_type \
            c_JOIN(TEMPLATE_TYPE, NAMES_GET(NAMES_TYPE, g_key)), \
            c_JOIN(TEMPLATE_PREFIX, NAMES_GET(NAMES_PREFIX, g_key))
    #endif
#endif

#define i_type NAMES_GET(NAMES_PREFIX, g_type)

typedef
#ifdef TEMPLATE_IS_UNION
    union
#else
    struct
#endif
        i_type NAMES_GET(NAMES_TYPE, g_type);
