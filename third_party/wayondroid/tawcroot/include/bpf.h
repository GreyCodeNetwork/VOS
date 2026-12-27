/* bpf(2) in `--init` sessions: maps only, kept in files. */
#pragma once
#include <stdint.h>

/* First bytes of a map file. The host (rootless_prep.cpp) makes one for
 * each map of the image's BPF objects, bound at the map's pin path below
 * /sys/fs/bpf. The entries follow: values of an array, or
 * { used, key, value } slots of a hash, every part padded to 8 bytes.
 * A ring buffer is mapped by its reader: a page of the reader's position,
 * one of the writer's, and the data twice. Nothing ever writes to ours. The
 * header sits where the reader's position goes, which is then past the
 * writer's 0: empty. */
#define TAWC_BPF_MAGIC 0x46504274u /* "tBPF" */
struct tawc_bpf_map {
    uint32_t magic, type, key_size, value_size, max_entries, flags;
    uint32_t slots;     /* hash: slots ever used, 0..max_entries */
    uint32_t pad;
};

void tawcroot_bpf_register(void);
