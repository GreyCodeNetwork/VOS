#include <cleat/test.h>
#include <cleat/generic/types.h>
#include <cleat/common_macros.h>
#include <cleat/failable.h>
#include <stc/cstr.h>

typedef struct {
    bool* dropped;
    int clone_count;
    int id;
} Struct0;
void struct_0_drop(Struct0* me) { *my dropped = true; }
Struct0 struct_0_clone(Struct0 me) { me.clone_count++; return me; }

#define g_keyclass Struct0, struct_0
#include <cleat/generic/vec.h>

#define g_type CustomMap, custom_map
#define g_keypro CStr, cstr
#define g_valclass Struct0, struct_0
#include <cleat/generic/hmap.h>

#define g_keypro CStr, cstr
#define g_valclass Struct0, struct_0
#include <cleat/generic/hmap.h>

#define g_keypro CStr, cstr
#define g_include_key
#define g_valclass Struct0, struct_0
#include <cleat/generic/hmap.h>

#define g_keyclass Struct0, struct_0
#include <cleat/generic/arc.h>

// #define g_keyclass ArcStruct0, arc_struct_0
// #define g_cmp(a, b) c_default_cmp(a.ref, b.ref)
// #include "generic/sset.h"

typedef struct Struct1 Struct1;

g_declare_hmap(cstr, Struct1, struct_1);

struct Struct1 {
    bool* dropped;
    int id;
};
void struct_1_drop(Struct1* me) { if (my dropped) *my dropped = true; }

#define g_keyclass Struct1, struct_1
#define g_no_clone
#include <cleat/generic/vec.h>

#define g_keypro CStr, cstr
#define g_valclass Struct1, struct_1
#define g_no_clone
#define g_declared
#include <cleat/generic/hmap.h>

#define g_keypro CStr, cstr
#define g_valclass Struct1, struct_1
#define g_no_clone
#include <cleat/generic/smap.h>

test(generic_vec_0) {
    VecStruct0 vec = vec_struct_0_init();
    bool dropped = false;
    vec_struct_0_push(&vec, (Struct0){.dropped = &dropped});
    test_int_eq(vec_struct_0_at(&vec, 0)->clone_count, 0);
    VecStruct0 vec2 = vec_struct_0_clone(vec);
    test_int_eq(vec_struct_0_size(&vec2), 1);
    test_int_eq(vec_struct_0_at(&vec2, 0)->clone_count, 1);
    test_false(dropped);
    vec_struct_0_drop(&vec);
    test_true(dropped);
    vec_struct_0_drop(&vec2);
}

test(generic_vec_1) {
    VecStruct1 vec = vec_struct_1_init();
    bool dropped_a = false;
    bool dropped_b = false;
    vec_struct_1_push(&vec, (Struct1){.dropped = &dropped_a});
    vec_struct_1_push(&vec, (Struct1){.dropped = &dropped_b});
    vec_struct_1_drop(&vec);
    test_true(dropped_a);
    test_true(dropped_b);
}

test(custom_map) {
    CustomMap hmap = custom_map_init();
    bool dropped = false;
    custom_map_insert(&hmap, cstr_from("key"), (Struct0){.dropped = &dropped});
    test_false(dropped);
    custom_map_drop(&hmap);
    test_true(dropped);
}

test(hmap_0) {
    HMapStruct0 hmap = hmap_struct_0_init();
    bool dropped = false;
    hmap_struct_0_insert(&hmap, cstr_from("key"), (Struct0){.dropped = &dropped});
    test_false(dropped);
    hmap_struct_0_drop(&hmap);
    test_true(dropped);
}

test(hmap_1) {
    HMapCStrStruct0 hmap = hmap_cstr_struct_0_init();
    bool dropped = false;
    hmap_cstr_struct_0_insert(&hmap, cstr_from("key"), (Struct0){.dropped = &dropped});
    test_false(dropped);
    hmap_cstr_struct_0_drop(&hmap);
    test_true(dropped);
}

test(hmap_2) {
    HMapCStrStruct0 hmap = hmap_cstr_struct_0_init();
    bool dropped = false;
    hmap_cstr_struct_0_insert(&hmap, cstr_from("key"), (Struct0){.dropped = &dropped});
    test_false(dropped);
    hmap_cstr_struct_0_drop(&hmap);
    test_true(dropped);
}

test(hmap_3) {
    HMapStruct1 hmap = hmap_struct_1_init();
    bool dropped = false;
    hmap_struct_1_insert(&hmap, cstr_from("key"), (Struct1){.dropped = &dropped});
    test_false(dropped);
    hmap_struct_1_drop(&hmap);
    test_true(dropped);
}

test(arc_0) {
    bool dropped = false;
    ArcStruct0 arc = arc_struct_0_make((Struct0){ .dropped = &dropped });
    ArcStruct0 arc2 = arc_struct_0_clone(arc);
    test_int_eq(arc.get->clone_count, 0);
    test_false(dropped);
    arc_struct_0_drop(&arc);
    test_int_eq(arc.get->clone_count, 0);
    test_false(dropped);
    arc_struct_0_drop(&arc2);
    test_true(dropped);
}

test(for_each_vec) {
    VecStruct1 vec = vec_struct_1_init();
    vec_struct_1_push(&vec, (Struct1){.id = 10});
    vec_struct_1_push(&vec, (Struct1){.id = 20});
    vec_struct_1_push(&vec, (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each (i, vec_struct_1, &vec) {
        cstr_append_fmt(&result, "(%zd %d)", i_index, i->id);
    }
    test_cstr_eq(result, "(0 10)(1 20)(2 30)");
    vec_struct_1_drop(&vec);
}

test(for_each_vec_break) {
    VecStruct1 vec = vec_struct_1_init();
    vec_struct_1_push(&vec, (Struct1){.id = 10});
    vec_struct_1_push(&vec, (Struct1){.id = 20});
    vec_struct_1_push(&vec, (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each (i, vec_struct_1, &vec) {
        cstr_append_fmt(&result, "(%zd %d)", i_index, i->id);
        break;
    }
    test_cstr_eq(result, "(0 10)");
    vec_struct_1_drop(&vec);
}

test(for_each_smap) {
    SMapStruct1 smap = smap_struct_1_init();
    smap_struct_1_insert(&smap, cstr_from("a"), (Struct1){.id = 10});
    smap_struct_1_insert(&smap, cstr_from("c"), (Struct1){.id = 20});
    smap_struct_1_insert(&smap, cstr_from("b"), (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each (i, smap_struct_1, &smap) {
        cstr_append_fmt(&result, "(%zd %s %d)", i_index, cstr_str(&i->first), i->second.id);
    }
    test_cstr_eq(result, "(0 a 10)(1 b 30)(2 c 20)");
    smap_struct_1_drop(&smap);
}

test(for_each_kv) {
    SMapStruct1 smap = smap_struct_1_init();
    smap_struct_1_insert(&smap, cstr_from("a"), (Struct1){.id = 10});
    smap_struct_1_insert(&smap, cstr_from("c"), (Struct1){.id = 20});
    smap_struct_1_insert(&smap, cstr_from("b"), (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each_kv (ik, iv, smap_struct_1, &smap) {
        cstr_append_fmt(&result, "(%zd %s %d)", ik_index, cstr_str(ik), iv->id);
    }
    test_cstr_eq(result, "(0 a 10)(1 b 30)(2 c 20)");
    smap_struct_1_drop(&smap);
}

test(for_each_kv_key_unused) {
    SMapStruct1 smap = smap_struct_1_init();
    smap_struct_1_insert(&smap, cstr_from("a"), (Struct1){.id = 10});
    smap_struct_1_insert(&smap, cstr_from("c"), (Struct1){.id = 20});
    smap_struct_1_insert(&smap, cstr_from("b"), (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each_kv (ik, iv, smap_struct_1, &smap) {
        cstr_append_fmt(&result, "(%zd %d)", ik_index, iv->id);
    }
    test_cstr_eq(result, "(0 10)(1 30)(2 20)");
    smap_struct_1_drop(&smap);
}

test(for_each_kv_val_unused) {
    SMapStruct1 smap = smap_struct_1_init();
    smap_struct_1_insert(&smap, cstr_from("a"), (Struct1){.id = 10});
    smap_struct_1_insert(&smap, cstr_from("c"), (Struct1){.id = 20});
    smap_struct_1_insert(&smap, cstr_from("b"), (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each_kv (ik, iv, smap_struct_1, &smap) {
        cstr_append_fmt(&result, "(%zd %s)", ik_index, cstr_str(ik));
    }
    test_cstr_eq(result, "(0 a)(1 b)(2 c)");
    smap_struct_1_drop(&smap);
}

test(for_each_kv_break) {
    SMapStruct1 smap = smap_struct_1_init();
    smap_struct_1_insert(&smap, cstr_from("a"), (Struct1){.id = 10});
    smap_struct_1_insert(&smap, cstr_from("c"), (Struct1){.id = 20});
    smap_struct_1_insert(&smap, cstr_from("b"), (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each_kv (ik, iv, smap_struct_1, &smap) {
        cstr_append_fmt(&result, "(%zd %s %d)", ik_index, cstr_str(ik), iv->id);
        break;
    }
    test_cstr_eq(result, "(0 a 10)");
    smap_struct_1_drop(&smap);
}

static int g_for_each_reverse_eval_count = 0;
static VecStruct1* for_each_reverse_count_eval(VecStruct1* v) {
    g_for_each_reverse_eval_count++;
    return v;
}

test(for_each_reverse_evaluates_container_once) {
    // for_each (forward) evaluates its container expression exactly once. for_each_reverse
    // expands __VA_ARGS__ twice (in _size and _rbegin), so a side-effecting/expensive
    // container expression is evaluated twice -- a silent footgun.
    VecStruct1 vec = vec_struct_1_init();
    vec_struct_1_push(&vec, (Struct1){.id = 10});
    vec_struct_1_push(&vec, (Struct1){.id = 20});
    g_for_each_reverse_eval_count = 0;
    for_each_reverse (i, vec_struct_1, for_each_reverse_count_eval(&vec)) {
        ignore i;
    }
    test_int_eq(g_for_each_reverse_eval_count, 1);
    vec_struct_1_drop(&vec);
}

test(for_each_reverse_vec) {
    VecStruct1 vec = vec_struct_1_init();
    vec_struct_1_push(&vec, (Struct1){.id = 10});
    vec_struct_1_push(&vec, (Struct1){.id = 20});
    vec_struct_1_push(&vec, (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each_reverse (i, vec_struct_1, &vec) {
        cstr_append_fmt(&result, "(%zd %d)", i_index, i->id);
    }
    test_cstr_eq(result, "(2 30)(1 20)(0 10)");
    vec_struct_1_drop(&vec);
}

test(for_each_reverse_vec_break) {
    VecStruct1 vec = vec_struct_1_init();
    vec_struct_1_push(&vec, (Struct1){.id = 10});
    vec_struct_1_push(&vec, (Struct1){.id = 20});
    vec_struct_1_push(&vec, (Struct1){.id = 30});
    cstr result = cstr_lit("");
    for_each_reverse (i, vec_struct_1, &vec) {
        cstr_append_fmt(&result, "(%zd %d)", i_index, i->id);
        break;
    }
    test_cstr_eq(result, "(2 30)");
    vec_struct_1_drop(&vec);
}
