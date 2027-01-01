/* See include/proc_shadow.h for the public surface and rationale. */

#include <stddef.h>
#include <stdint.h>

#include <sys/stat.h>

#include "errno_neg.h"
#include "fdtab.h"
#include "filter.h"
#include "io.h"
#include "loader_map.h"
#include "path.h"
#include "path_scratch.h"
#include "proc_rewrite.h"
#include "namespace.h"
#include "proc_shadow.h"
#include "proc_tcp.h"
#include "raw_sys.h"
#include "syscalls_fs.h"
#include "sysnr.h"
#include "tawc_string.h"
#include "tawc_uapi.h"
#include "usercopy.h"

/* Fast-out: can this fd-relative path compose into a /proc/<x> or
 * /sys/fs/selinux/<x> path we shadow or reverse-translate? Every such
 * path ends in one of a few leaf names (or a numeric fd for
 * /proc/<pid>/fd/<n>) whatever the dirfd, so test the last component.
 * Library names, dotfiles and the rest of ordinary fd-relative traffic
 * skip the readlinkat. */
int tawcroot_could_be_proc_relative(const char *p)
{
	static const char *const leaves[] = {
		"maps", "stat", "version", "uptime", "loadavg", "devices",
		"tcp", "tcp6", "overflowuid", "overflowgid",
		"exe", "cwd", "root",
		"status", "enforce", "deny_unknown", "policyvers", "mls",
		"checkreqprot", "class", "index", "perms", "create", "access",
		"context", "user",
	};
	if (tawc_starts_with(p, "class/") || tawc_starts_with(p, "perms/"))
		return 1;
	const char *leaf = p;
	for (const char *q = p; *q; q++)
		if (*q == '/' && q[1]) leaf = q + 1;
	size_t n = 0;
	while (leaf[n] && leaf[n] != '/') n++;
	if (n == 0) return 0;
	int digits = 1;
	for (size_t i = 0; i < n; i++)
		if (leaf[i] < '0' || leaf[i] > '9') digits = 0;
	if (digits) return 1;
	for (size_t k = 0; k < sizeof leaves / sizeof leaves[0]; k++) {
		size_t i = 0;
		while (i < n && leaves[k][i] == leaf[i]) i++;
		if (i == n && leaves[k][i] == 0) return 1;
	}
	return 0;
}


/* Return 1 iff `n` names our process: either our TGID (== getpid()) or
 * a TID belonging to it. Validation reads `/proc/<n>/status` and checks
 * the `Tgid:` line. Unknown / non-existent / cross-process TIDs return 0.
 *
 * Not cached: only the /proc/<n>/<x> path-classification call sites
 * reach here, and the common case (n == TGID) short-circuits without
 * any syscall. Per-thread crash dumpers walking every TID is the worst
 * case; if it ever shows up as hot we can stick a small MRU here. */
static int is_my_tid(long n)
{
	if (n <= 0 || n > 0x7fffffff) return 0;
	long mypid = TAWC_RAW(TAWC_SYS_getpid, 0, 0, 0, 0, 0, 0);
	if (n == mypid) return 1;

	char path[64];
	size_t pos = 0;
	if (tawc_str_append(path, sizeof path, &pos, "/proc/") ||
	    tawc_str_append_dec(path, sizeof path, &pos, n) ||
	    tawc_str_append(path, sizeof path, &pos, "/status"))
		return 0;

	long fd = tawc_openat(AT_FDCWD, path,
			      O_RDONLY | O_CLOEXEC, 0);
	if (fd < 0) return 0;
	char buf[512];
	long r = tawc_read((int)fd, buf, sizeof buf - 1);
	tawc_close((int)fd);
	if (r <= 0) return 0;
	buf[r] = 0;

	/* Walk lines looking for "Tgid:". The kernel emits it within the
	 * first ~12 lines, well inside the 511-byte read. Anchor at start
	 * of line so a hypothetical other field whose value happens to
	 * contain the byte sequence "Tgid:" can't fool the scan. */
	const char *p = buf;
	while (*p) {
		if ((p == buf || p[-1] == '\n') &&
		    p[0] == 'T' && p[1] == 'g' && p[2] == 'i' &&
		    p[3] == 'd' && p[4] == ':') {
			p += 5;
			while (*p == ' ' || *p == '\t') p++;
			long parsed = 0;
			while (*p >= '0' && *p <= '9') {
				parsed = parsed * 10 + (*p - '0');
				p++;
			}
			return parsed == mypid;
		}
		while (*p && *p != '\n') p++;
		if (*p == '\n') p++;
	}
	return 0;
}

/* If `path` is "/proc/self/<x>", "/proc/thread-self/<x>" or
 * "/proc/<tid>/<x>", return a pointer to "<x>" and set `*tid_out` to
 * the effective tid: -1 for a literal "self"/"thread-self" (both name
 * our process; every synthesized target — maps, exe, cwd, fd — is
 * per-mm/per-process, so the thread distinction doesn't matter here,
 * and letting thread-self fall through leaked untranslated host paths
 * via thread-self/maps and libtawcroot.so via thread-self/exe), else
 * the numeric tid. Ownership is NOT resolved here — the
 * caller decides via resolve_mine(), so classifications that don't
 * care (fd links) skip the /proc/<n>/status read entirely. Also peels
 * an optional "task/<tid>/" segment after `self/` or `<tid>/`, since
 * /proc/<pid>/task/<tid>/maps is per-mm (identical to .../maps) and
 * /exe is a symlink to the same exe; a peeled inner tid replaces the
 * effective tid (the kernel ENOENTs a task dir under the wrong pid, so
 * a mixed self/foreign pairing never produces output anyway). Returns
 * NULL when the shape doesn't match at all.
 *
 * Strict on the prefix bytes: paths like "/proc/foo/../self/exe" are
 * caught only after the guest's libc canonicalizes them (the typical
 * flow). */
static const char *strip_pid_prefix_rel(const char *t, long *tid_out)
{
	*tid_out = -1;
	const char *after_pid;
	if (t[0] == 's' && t[1] == 'e' && t[2] == 'l' && t[3] == 'f' &&
	    t[4] == '/') {
		after_pid = t + 5;
	} else if (t[0] == 't' && t[1] == 'h' && t[2] == 'r' &&
		   t[3] == 'e' && t[4] == 'a' && t[5] == 'd' &&
		   t[6] == '-' && t[7] == 's' && t[8] == 'e' &&
		   t[9] == 'l' && t[10] == 'f' && t[11] == '/') {
		after_pid = t + 12;
	} else if (t[0] >= '0' && t[0] <= '9') {
		long n = 0;
		const char *p = t;
		while (*p >= '0' && *p <= '9') {
			n = n * 10 + (*p - '0'); p++;
			if (n > 0x7fffffff) return 0;
		}
		if (p[0] != '/') return 0;
		*tid_out = n;
		after_pid = p + 1;
	} else {
		return 0;
	}

	/* Optional "task/<tid>/" peel. On any structural problem with the
	 * inner segment (no digits, overflow, missing trailing slash) we
	 * leave `after_pid` alone; the caller's tail-match (e.g. against
	 * "maps") then fails and synthesis doesn't fire. `/proc/self/task/`
	 * itself is never a synthesis target, so the difference is
	 * academic. */
	if (after_pid[0] == 't' && after_pid[1] == 'a' &&
	    after_pid[2] == 's' && after_pid[3] == 'k' &&
	    after_pid[4] == '/') {
		const char *q = after_pid + 5;
		long m = 0;
		const char *p = q;
		while (*p >= '0' && *p <= '9') {
			m = m * 10 + (*p - '0'); p++;
			if (m > 0x7fffffff) return after_pid;
		}
		if (p == q || p[0] != '/') return after_pid;
		*tid_out = m;
		return p + 1;
	}
	return after_pid;
}

static const char *strip_proc_pid_prefix(const char *path, long *tid_out)
{
	*tid_out = -1;
	if (path[0] != '/' || path[1] != 'p' || path[2] != 'r' ||
	    path[3] != 'o' || path[4] != 'c' || path[5] != '/')
		return 0;
	return strip_pid_prefix_rel(path + 6, tid_out);
}

/* Resolve a strip_proc_pid_prefix tid to "names our process". -1
 * ("self") is ours by definition; numeric tids pay the status read. */
static int resolve_mine(long tid)
{
	/* An --init session's init shares our root view. */
	if (tid > 0 && tid == tawcroot_namespace.init_pid &&
	    (tawcroot_namespace.session & TAWC_NS_INIT_SESSION))
		return 1;
	return tid < 0 ? 1 : is_my_tid(tid);
}

/* Byte length of the dir/entry MAGIC LINK prefix in a /proc-relative
 * suffix (no leading "/proc/") — the shapes where a syscall acts on the
 * host inode the link names (or resolves through) rather than on a
 * procfs file:
 *
 *   (self|thread-self|<pid>)/(task/<tid>/)?(fd|map_files)/<entry>
 *   (self|thread-self|<pid>)/(task/<tid>/)?(cwd|root)
 *
 * Callers readlink exactly the returned prefix (kernel ground truth,
 * also right when the path resolves THROUGH the link, e.g.
 * self/fd/3/sub or self/cwd/name). 0 = no match. Lives here, sharing
 * strip_pid_prefix_rel, so the grammar can't drift from the shadow
 * classifiers' (an earlier copy in syscalls_fs.c missed task/<tid>/).
 *
 * `kind` (optional) reports which containment rule the link falls
 * under — see the TAWCROOT_PROC_MAGIC_* comments in proc_shadow.h.
 * Ownership is resolved (one /proc/<n>/status read for a numeric pid
 * that isn't ours) only when the caller asks for a kind AND the grammar
 * already matched, so the prefix-only callers pay nothing. */
static size_t magic_link_prefix(const char *suf, int *kind)
{
	if (kind) *kind = TAWCROOT_PROC_MAGIC_NONE;
	long tid;
	const char *tail = strip_pid_prefix_rel(suf, &tid);
	if (!tail) return 0;
	const char *p;
	if (tawc_starts_with(tail, "fd/")) {
		p = tail + 3;
	} else if (tawc_starts_with(tail, "map_files/")) {
		p = tail + 10;
	} else if (tail[0] == 'c' && tail[1] == 'w' && tail[2] == 'd' &&
		   (tail[3] == 0 || tail[3] == '/')) {
		if (kind) *kind = TAWCROOT_PROC_MAGIC_CONTAIN;
		return (size_t)(tail + 3 - suf);
	} else if (tail[0] == 'r' && tail[1] == 'o' && tail[2] == 'o' &&
		   tail[3] == 't' && (tail[4] == 0 || tail[4] == '/')) {
		if (kind)
			*kind = resolve_mine(tid) ? TAWCROOT_PROC_MAGIC_ROOT_OWN
						  : TAWCROOT_PROC_MAGIC_CONTAIN;
		return (size_t)(tail + 4 - suf);
	} else {
		return 0;
	}
	const char *start = p;
	while (*p && *p != '/') p++;
	if (p == start) return 0;
	if (kind)
		*kind = resolve_mine(tid) ? TAWCROOT_PROC_MAGIC_FD_OWN
					  : TAWCROOT_PROC_MAGIC_CONTAIN;
	return (size_t)(p - suf);
}

size_t tawcroot_proc_magic_link_prefix(const char *suf)
{
	return magic_link_prefix(suf, 0);
}

size_t tawcroot_proc_magic_link_classify(const char *suf, int *kind)
{
	return magic_link_prefix(suf, kind);
}

/* Compose `dirfd`'s host path (resolved via /proc/self/fd/<n>) with a
 * relative guest path into `out`. Used to catch fd-relative /proc/self
 * accesses (e.g. openat(proc_dir_fd, "self/maps", ...)) before
 * strip_proc_self_prefix runs. Returns the composed length on success
 * or -errno. Caller passes the literal guest-supplied relative string;
 * dirfd must be non-negative and != AT_FDCWD. */
long tawcroot_compose_fd_relative(int dirfd, const char *gpath_str,
				char *out, size_t cap)
{
	if (dirfd < 0 || dirfd == AT_FDCWD) return TAWC_EINVAL;
	if (gpath_str[0] == '/') return TAWC_EINVAL;

	long n = tawcroot_proc_fd_to_host_path(dirfd, out, cap);
	if (n < 0) return n;
	size_t dl = (size_t)n;
	long e = 0;
	if (out[dl - 1] != '/') e = tawc_str_append(out, cap, &dl, "/");
	if (!e) e = tawc_str_append(out, cap, &dl, gpath_str);
	return e ? e : (long)dl;
}

int tawcroot_proc_link_classify(const char *path)
{
	long tid;
	const char *tail = strip_proc_pid_prefix(path, &tid);
	if (!tail) return TAWCROOT_PROC_LINK_NONE;
	if (tawc_streq(tail, "exe"))
		return resolve_mine(tid) ? TAWCROOT_PROC_LINK_EXE_SELF
					 : TAWCROOT_PROC_LINK_EXE_OTHER;
	/* Cross-process cwd links pass the kernel bytes through verbatim,
	 * like the rest of cross-process /proc — only ours synthesizes. */
	if (tawc_streq(tail, "cwd"))
		return resolve_mine(tid) ? TAWCROOT_PROC_LINK_CWD
					 : TAWCROOT_PROC_LINK_NONE;
	/* fd links: pid ownership is irrelevant (the readlink result is
	 * reverse-translated by prefix, equally correct for sibling
	 * tawcroot processes and a no-op for outside-view targets), so
	 * the status read is skipped entirely. */
	if (tail[0] == 'f' && tail[1] == 'd' && tail[2] == '/') {
		const char *p = tail + 3;
		if (*p < '0' || *p > '9') return TAWCROOT_PROC_LINK_NONE;
		while (*p >= '0' && *p <= '9') p++;
		if (*p == 0) return TAWCROOT_PROC_LINK_FD;
	}
	return TAWCROOT_PROC_LINK_NONE;
}

int tawcroot_proc_exe_classify(const char *path)
{
	switch (tawcroot_proc_link_classify(path)) {
	case TAWCROOT_PROC_LINK_EXE_SELF:  return TAWCROOT_PROC_EXE_SELF;
	case TAWCROOT_PROC_LINK_EXE_OTHER: return TAWCROOT_PROC_EXE_OTHER;
	default:                           return TAWCROOT_PROC_EXE_NONE;
	}
}

int tawcroot_is_proc_self_exe(const char *path)
{
	return tawcroot_proc_exe_classify(path) == TAWCROOT_PROC_EXE_SELF;
}

int tawcroot_is_proc_self_cwd(const char *path)
{
	return tawcroot_proc_link_classify(path) == TAWCROOT_PROC_LINK_CWD;
}

int tawcroot_is_proc_fd_link(const char *path)
{
	return tawcroot_proc_link_classify(path) == TAWCROOT_PROC_LINK_FD;
}

int tawcroot_proc_self_fd_num(const char *path)
{
	long tid;
	const char *tail = strip_proc_pid_prefix(path, &tid);
	if (!tail || tail[0] != 'f' || tail[1] != 'd' || tail[2] != '/')
		return -1;
	const char *p = tail + 3;
	long n = 0;
	if (*p < '0' || *p > '9') return -1;
	while (*p >= '0' && *p <= '9') {
		n = n * 10 + (*p - '0'); p++;
		if (n > 0x7fffffff) return -1;
	}
	if (*p != 0 || !resolve_mine(tid)) return -1;
	return (int)n;
}

static int is_proc_self_maps(const char *path)
{
	long tid;
	const char *tail = strip_proc_pid_prefix(path, &tid);
	return tail && tawc_streq(tail, "maps") && resolve_mine(tid);
}

/* The one classifier behind all four surfaces. Every shadowed path is
 * under /proc, so the prefix test fast-outs the overwhelming majority
 * of stats and accesses before any string compare.
 *
 * /proc/bus/pci: only the `devices` file matches. The directory itself
 * and its per-bus subdirs are not shadowed — guests that want to walk
 * them get the kernel's normal -EACCES, same as before. */
int tawcroot_proc_shadow_classify(const char *path)
{
	/* selinuxfs: an app may neither read nor map these; Android's
	 * userspace (installd, libselinux's status page) gives up without
	 * them. The guest's policy is enforced by nothing, so: permissive. */
	if (tawc_starts_with(path, "/sys/fs/selinux/")) {
		const char *rel = path + 16;
		if (tawc_streq(rel, "status"))
			return TAWCROOT_PROC_SHADOW_SELINUX_STATUS;
		if (tawc_streq(rel, "enforce"))
			return TAWCROOT_PROC_SHADOW_SELINUX_ENFORCE;
		/* Android 10+ looks up permissions here, and permissive
		 * mode / missing classes depend on allow-unknown = 0. */
		if (tawc_streq(rel, "deny_unknown"))
			return TAWCROOT_PROC_SHADOW_SELINUX_DENY_UNKNOWN;
		if (tawc_streq(rel, "policyvers"))
			return TAWCROOT_PROC_SHADOW_SELINUX_POLICYVERS;
		if (tawc_streq(rel, "mls"))
			return TAWCROOT_PROC_SHADOW_SELINUX_MLS;
		if (tawc_streq(rel, "checkreqprot"))
			return TAWCROOT_PROC_SHADOW_SELINUX_CHECKREQPROT;
		return TAWCROOT_PROC_SHADOW_NONE;
	}
	if (!tawc_starts_with(path, "/proc/"))
		return TAWCROOT_PROC_SHADOW_NONE;
	long tid;
	const char *tail = strip_proc_pid_prefix(path, &tid);
	if (!tail) tail = path + 6;
	if (tawc_streq(tail, "net/tcp") || tawc_streq(tail, "net/tcp6")) {
		if (tail != path + 6 && !resolve_mine(tid))
			return TAWCROOT_PROC_SHADOW_NONE;
		return tawc_streq(tail, "net/tcp") ? TAWCROOT_PROC_SHADOW_TCP
						: TAWCROOT_PROC_SHADOW_TCP6;
	}
	if (tawc_streq(path, "/proc/sys/kernel/overflowuid"))
		return TAWCROOT_PROC_SHADOW_OVERFLOWUID;
	if (tawc_streq(path, "/proc/sys/kernel/overflowgid"))
		return TAWCROOT_PROC_SHADOW_OVERFLOWGID;
	if (tawc_streq(path, "/proc/bus/pci/devices"))
		return TAWCROOT_PROC_SHADOW_PCI_DEVICES;
	if (tawc_streq(path, "/proc/stat"))
		return TAWCROOT_PROC_SHADOW_STAT;
	if (tawc_streq(path, "/proc/version"))
		return TAWCROOT_PROC_SHADOW_VERSION;
	if (tawc_streq(path, "/proc/uptime"))
		return TAWCROOT_PROC_SHADOW_UPTIME;
	if (tawc_streq(path, "/proc/loadavg"))
		return TAWCROOT_PROC_SHADOW_LOADAVG;
	/* Last: the only kind whose match can cost a /proc/<n>/status
	 * read (numeric-pid ownership resolution). */
	if (is_proc_self_maps(path))
		return TAWCROOT_PROC_SHADOW_MAPS;
	return TAWCROOT_PROC_SHADOW_NONE;
}

/* /proc/self/maps shadow fd. Read the kernel's maps file in full,
 * reverse-translate each path field via the rootfs/bind tables, and
 * write the result into a memfd that we hand back to the guest.
 *
 * Both buffers GROW as needed rather than capping at a fixed size: a
 * Firefox-scale process (>10k mappings) overflows a 1 MiB cap, and the
 * old code truncated the read mid-line (the rewriter then processed a
 * cut-off partial line) and ENOSPC'd when reverse-translation made the
 * output longer than the input. We start at 1 MiB (covers most
 * processes in one allocation, minimising self-perturbation of the
 * maps we're reading) and double on demand.
 *
 * All allocations are anonymous mmaps (not on the SIGSYS handler's tiny
 * stack) and freed before return. memfd_create needs no privileges and
 * works on every kernel we target (≥ 3.17). */
#define MAPS_BUF_SIZE  ((size_t)1 << 20)
/* Hard ceiling so a runaway never exhausts address space; 256 MiB is
 * orders of magnitude past any real /proc/self/maps. */
#define MAPS_BUF_MAX   ((size_t)256 << 20)

static long maps_mmap(size_t cap)
{
	long r = tawc_mmap(0, cap, TAWC_MM_PROT_READ | TAWC_MM_PROT_WRITE,
			   TAWC_MM_MAP_PRIVATE | TAWC_MM_MAP_ANON, -1, 0);
	if (r < 0 && r > -4096) return r;
	if (r == 0) return TAWC_ENOMEM;
	return r;
}

/* Read the whole of an already-open fd into a growable anonymous
 * mapping. On success sets the region and cap out-params to the mapping
 * and returns the byte length; on failure unmaps and returns -errno. */
static long read_all_growable(int fd, long *region, size_t *cap)
{
	size_t c = MAPS_BUF_SIZE;
	long reg = maps_mmap(c);
	if (reg < 0) return reg;
	char *buf = (char *)(uintptr_t)reg;
	size_t len = 0;
	for (;;) {
		if (len == c) {
			if (c >= MAPS_BUF_MAX) break;  /* ceiling: stop reading */
			size_t nc = c * 2;
			long nreg = maps_mmap(nc);
			if (nreg < 0) {
				(void)tawc_munmap((void *)(uintptr_t)reg, c);
				return nreg;
			}
			char *nbuf = (char *)(uintptr_t)nreg;
			for (size_t k = 0; k < len; k++) nbuf[k] = buf[k];
			(void)tawc_munmap((void *)(uintptr_t)reg, c);
			reg = nreg; buf = nbuf; c = nc;
		}
		long n = tawc_read(fd, buf + len, c - len);
		if (n == 0) break;
		if (n < 0) {
			(void)tawc_munmap((void *)(uintptr_t)reg, c);
			return n;
		}
		len += (size_t)n;
	}
	*region = reg;
	*cap = c;
	return (long)len;
}

/* Create a CLOEXEC memfd preloaded with `len` bytes and rewound to
 * offset 0. Returns the fd or -errno. */
static long memfd_from_bytes(const char *name, const char *bytes, size_t len)
{
	long memfd = tawc_memfd_create(name, 1U /*MFD_CLOEXEC*/);
	if (memfd < 0) return memfd;
	size_t written = 0;
	while (written < len) {
		long w = tawc_write((int)memfd, bytes + written,
				    len - written);
		if (w <= 0) {
			tawc_close((int)memfd);
			return w < 0 ? w : TAWC_EFAULT;
		}
		written += (size_t)w;
	}
	long sk = tawc_lseek((int)memfd, 0, 0 /*SEEK_SET*/);
	if (sk < 0) {
		tawc_close((int)memfd);
		return sk;
	}
	return memfd;
}

static long open_proc_maps_shadow(void)
{
	long src = tawc_openat(AT_FDCWD, "/proc/self/maps",
			       O_RDONLY | O_CLOEXEC, 0);
	if (src < 0) return src;

	long in_region;
	size_t in_cap;
	long in_len = read_all_growable((int)src, &in_region, &in_cap);
	tawc_close((int)src);
	if (in_len < 0) return in_len;
	char *in_buf = (char *)(uintptr_t)in_region;

	tawcroot_proc_rewrite_ctx ctx = {
		.rootfs_host_path     = tawcroot_rootfs_host_path,
		.rootfs_host_path_len = tawcroot_rootfs_host_path_len,
		.binds                = tawcroot_binds,
		.n_binds              = tawcroot_n_binds,
	};

	/* Output: reverse-translation can lengthen lines (a bind dst
	 * longer than its src), so size above the input by half again plus
	 * a megabyte and grow-retry on ENOSPC. */
	size_t out_cap = (size_t)in_len + (size_t)in_len / 2 + MAPS_BUF_SIZE;
	long out_region = maps_mmap(out_cap);
	if (out_region < 0) {
		(void)tawc_munmap((void *)(uintptr_t)in_region, in_cap);
		return out_region;
	}
	long out_len;
	for (;;) {
		out_len = tawcroot_proc_maps_rewrite(
			&ctx, in_buf, (size_t)in_len,
			(char *)(uintptr_t)out_region, out_cap);
		if (out_len != TAWC_ENOSPC) break;
		if (out_cap >= MAPS_BUF_MAX) break;  /* ceiling */
		(void)tawc_munmap((void *)(uintptr_t)out_region, out_cap);
		out_cap *= 2;
		out_region = maps_mmap(out_cap);
		if (out_region < 0) {
			(void)tawc_munmap((void *)(uintptr_t)in_region, in_cap);
			return out_region;
		}
	}
	(void)tawc_munmap((void *)(uintptr_t)in_region, in_cap);
	if (out_len < 0) {
		(void)tawc_munmap((void *)(uintptr_t)out_region, out_cap);
		return out_len;
	}
	long memfd = memfd_from_bytes("tawcroot-maps",
				      (const char *)(uintptr_t)out_region,
				      (size_t)out_len);
	(void)tawc_munmap((void *)(uintptr_t)out_region, out_cap);
	return memfd;
}

/* /proc/sys/kernel/overflow{uid,gid} shadow fd. Returns a memfd preloaded
 * with the Linux-conventional "65534\n" (documented in
 * Documentation/admin-guide/sysctl/kernel.rst). Stays in lockstep with
 * the kernel default; the value hasn't changed since the sysctl landed,
 * and uid/gid have always shared it. The `memfd_name` distinguishes
 * the two in /proc/self/fd/<fd> readlinks — "/memfd:tawcroot-overflowuid
 * (deleted)" — which is useful when reading the diagnostic output of a
 * guest that strerror()s its way through bwrap. */
static long open_proc_overflow_id_shadow(const char *memfd_name)
{
	return memfd_from_bytes(memfd_name, "65534\n", 6);
}

/* /proc/bus/pci/devices shadow fd. Returns an empty memfd — that's the
 * legitimate "no PCI devices visible" state that libpci's procfs back-
 * end is designed to handle. See the head-of-handle_openat comment for
 * why this matters (Mozilla glxtest -> WebRender disable cascade). The
 * memfd starts at offset 0 with size 0, so no write loop or lseek is
 * needed; -errno from memfd_create flows back to the guest verbatim,
 * same as the other two shadows. */
static long open_proc_bus_pci_devices_shadow(void)
{
	return tawc_memfd_create("tawcroot-pci-devices",
				 1U /*MFD_CLOEXEC*/);
}

static void realtime_now(long *sec, long *nsec)
{
	struct { long sec; long nsec; } rt = { 0, 0 };
	(void)TAWC_RAW(TAWC_SYS_clock_gettime, 0 /*CLOCK_REALTIME*/,
		       (long)&rt, 0, 0, 0, 0);
	*sec = rt.sec;
	*nsec = rt.nsec;
}

/* CLOCK_BOOTTIME as (seconds, centiseconds). Both /proc/uptime fields
 * and the /proc/stat idle line derive from this one helper — they have
 * to agree or procps computes a negative CPU usage. */
static void boottime_now(long *sec, long *cs)
{
	struct { long sec; long nsec; } bt = { 0, 0 };
	(void)TAWC_RAW(TAWC_SYS_clock_gettime, 7 /*CLOCK_BOOTTIME*/,
		       (long)&bt, 0, 0, 0, 0);
	if (bt.sec < 0) bt.sec = 0;
	*sec = bt.sec;
	*cs  = bt.nsec / 10000000;
}

static long open_proc_stat_shadow(void)
{
	long rt_sec, rt_nsec, up_sec, up_cs;
	realtime_now(&rt_sec, &rt_nsec);
	boottime_now(&up_sec, &up_cs);
	long btime = rt_sec - up_sec;
	if (btime < 1) btime = 1;
	/* USER_HZ is 100 on both supported arches. */
	long idle_ticks = up_sec * 100;

	char buf[256];
	size_t pos = 0;
	long e = 0;
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos, "cpu  0 0 0 ");
	if (!e) e = tawc_str_append_dec(buf, sizeof buf, &pos, idle_ticks);
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos,
	                            " 0 0 0 0 0 0\nintr 0\nctxt 0\nbtime ");
	if (!e) e = tawc_str_append_dec(buf, sizeof buf, &pos, btime);
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos,
	                            "\nprocesses 1\nprocs_running 1\n"
	                            "procs_blocked 0\n");
	if (e) return TAWC_EFAULT;
	return memfd_from_bytes("tawcroot-stat", buf, pos);
}

/* Append "<sec>.<cs>" with the centiseconds zero-padded to two digits,
 * the fixed shape every /proc/uptime parser expects. */
static long append_secs_cs(char *buf, size_t cap, size_t *pos,
			   long sec, long cs)
{
	long e = tawc_str_append_dec(buf, cap, pos, sec);
	if (!e) e = tawc_str_append(buf, cap, pos, cs < 10 ? ".0" : ".");
	if (!e) e = tawc_str_append_dec(buf, cap, pos, cs);
	return e;
}

/* /proc/version shadow fd. Android labels the real file
 * `u:object_r:proc_version:s0`, which untrusted_app may neither read
 * nor getattr, and the denial is dontaudit'ed so logcat shows nothing.
 * LibreOffice's `oosplash` stats it once and hard-exits with
 * "ERROR: /proc not mounted" when that fails, so a plain `libreoffice
 * --version` never starts. uname(2) is unaffected, so the real kernel
 * strings are available: the synthesized file has the kernel's own
 * shape — release, builder parenthetical, compiler parenthetical,
 * version — with only the two parentheticals invented.
 * `tawcroot@android` doubles as the marker the hosted tests grep for,
 * since a test host's real /proc/version IS readable and would
 * otherwise be indistinguishable from a passthrough. */
static long open_proc_version_shadow(void)
{
	/* Linux's `new_utsname`: six __NEW_UTS_LEN+1 == 65-byte fields. */
	struct { char f[6][65]; } uts;
	memset(&uts, 0, sizeof uts);
	if (TAWC_RAW(TAWC_SYS_uname, (long)&uts, 0, 0, 0, 0, 0) < 0)
		return TAWC_EIO;
	uts.f[2][64] = 0;
	uts.f[3][64] = 0;

	char buf[320];
	size_t pos = 0;
	long e = tawc_str_append(buf, sizeof buf, &pos, "Linux version ");
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos, uts.f[2]);
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos,
				    " (tawcroot@android) (tawcroot) ");
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos, uts.f[3]);
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos, "\n");
	if (e) return TAWC_EFAULT;
	return memfd_from_bytes("tawcroot-version", buf, pos);
}

/* /proc/uptime shadow fd. Also denied to untrusted_app; `uptime`, `w`
 * and procps in general want it. Idle is reported EQUAL to uptime,
 * matching the all-ticks-idle cpu line the /proc/stat shadow derives
 * from the same boottime_now(). */
static long open_proc_uptime_shadow(void)
{
	long sec, cs;
	boottime_now(&sec, &cs);

	char buf[96];
	size_t pos = 0;
	long e = append_secs_cs(buf, sizeof buf, &pos, sec, cs);
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos, " ");
	if (!e) e = append_secs_cs(buf, sizeof buf, &pos, sec, cs);
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos, "\n");
	if (e) return TAWC_EFAULT;
	return memfd_from_bytes("tawcroot-uptime", buf, pos);
}

/* /proc/loadavg shadow fd. Fixed zero loads (we cannot see the host
 * scheduler), one runnable of one, and our own pid as "last pid" —
 * every consumer treats that field as informational. */
static long open_proc_loadavg_shadow(void)
{
	char buf[96];
	size_t pos = 0;
	long e = tawc_str_append(buf, sizeof buf, &pos, "0.00 0.00 0.00 1/1 ");
	if (!e) e = tawc_str_append_dec(buf, sizeof buf, &pos,
					TAWC_RAW(TAWC_SYS_getpid,
						 0, 0, 0, 0, 0, 0));
	if (!e) e = tawc_str_append(buf, sizeof buf, &pos, "\n");
	if (e) return TAWC_EFAULT;
	return memfd_from_bytes("tawcroot-loadavg", buf, pos);
}

/* selinuxfs status page (struct selinux_status_t): version 1, sequence
 * 0 (no update in progress), permissive, policy load 0, deny_unknown 0.
 * A whole page, because libselinux maps one. */
static long open_selinux_status_shadow(void)
{
	long memfd = tawc_memfd_create("tawcroot-selinux-status", 1U /*MFD_CLOEXEC*/);
	if (memfd < 0) return memfd;
	const uint32_t status[5] = { 1, 0, 0, 0, 0 };
	if (TAWC_RAW(TAWC_SYS_ftruncate, memfd, 4096, 0, 0, 0, 0) != 0 ||
	    TAWC_RAW(TAWC_SYS_pwrite64, memfd, (long)status, sizeof status, 0, 0, 0) != (long)sizeof status) {
		tawc_close((int)memfd);
		return TAWC_EIO;
	}
	return memfd;
}

long tawcroot_proc_shadow_open(int kind)
{
	switch (kind) {
	case TAWCROOT_PROC_SHADOW_TCP: return tawcroot_tcp_open(0);
	case TAWCROOT_PROC_SHADOW_TCP6: return tawcroot_tcp_open(1);
	case TAWCROOT_PROC_SHADOW_MAPS:
		return open_proc_maps_shadow();
	case TAWCROOT_PROC_SHADOW_OVERFLOWUID:
		return open_proc_overflow_id_shadow("tawcroot-overflowuid");
	case TAWCROOT_PROC_SHADOW_OVERFLOWGID:
		return open_proc_overflow_id_shadow("tawcroot-overflowgid");
	case TAWCROOT_PROC_SHADOW_PCI_DEVICES:
		return open_proc_bus_pci_devices_shadow();
	case TAWCROOT_PROC_SHADOW_STAT:
		return open_proc_stat_shadow();
	case TAWCROOT_PROC_SHADOW_VERSION:
		return open_proc_version_shadow();
	case TAWCROOT_PROC_SHADOW_UPTIME:
		return open_proc_uptime_shadow();
	case TAWCROOT_PROC_SHADOW_LOADAVG:
		return open_proc_loadavg_shadow();
	case TAWCROOT_PROC_SHADOW_SELINUX_STATUS:
		return open_selinux_status_shadow();
	case TAWCROOT_PROC_SHADOW_SELINUX_ENFORCE:
		return memfd_from_bytes("tawcroot-selinux-enforce", "0", 1);
	case TAWCROOT_PROC_SHADOW_SELINUX_DENY_UNKNOWN:
		return memfd_from_bytes("tawcroot-selinux-deny-unknown", "0", 1);
	case TAWCROOT_PROC_SHADOW_SELINUX_POLICYVERS:
		return memfd_from_bytes("tawcroot-selinux-policyvers", "33", 2);
	case TAWCROOT_PROC_SHADOW_SELINUX_MLS:
		return memfd_from_bytes("tawcroot-selinux-mls", "1", 1);
	case TAWCROOT_PROC_SHADOW_SELINUX_CHECKREQPROT:
		return memfd_from_bytes("tawcroot-selinux-checkreqprot", "0", 1);
	default:
		return TAWC_EINVAL;
	}
}

/* ---- metadata surfaces ------------------------------------------------
 *
 * Deliberately NOT "build the memfd and fstat it": for MAPS that would
 * read and rewrite the whole maps file on every stat, and an `ls -l
 * /proc/self` stats a lot. A procfs regular-file inode is fully
 * describable without its content — mode, one link, root-owned, size 0,
 * "now" for all three times — so synthesize the numbers directly.
 */

/* Device of the procfs mount. /proc itself is readable and statable
 * (Android's denials are per-file labels, not the mount), so one probe
 * serves the process lifetime; racing probers all store the same value.
 * Nothing in the target workloads compares st_dev, but keeping the
 * shadows on the procfs device costs one syscall total. */
static unsigned int proc_dev_major_cache, proc_dev_minor_cache;
static int proc_dev_known;

static void proc_dev_probe(void)
{
	if (proc_dev_known) return;
	struct statx sx;
	memset(&sx, 0, sizeof sx);
	if (TAWC_RAW(TAWC_SYS_statx, AT_FDCWD, (long)"/proc", 0,
		     STATX_INO, (long)&sx, 0) != 0)
		return;
	proc_dev_major_cache = sx.stx_dev_major;
	proc_dev_minor_cache = sx.stx_dev_minor;
	proc_dev_known = 1;
}

/* A fixed per-kind inode, parked far above any real procfs number so it
 * can't collide with one the guest saw through a passthrough stat. */
static unsigned long shadow_ino(int kind)
{
	return 0x7a77c0000000UL + (unsigned long)kind;
}

long tawcroot_proc_shadow_stat(int kind, struct stat *out)
{
	if (kind <= TAWCROOT_PROC_SHADOW_NONE ||
	    kind > TAWCROOT_PROC_SHADOW_KIND_MAX)
		return TAWC_EINVAL;
	proc_dev_probe();
	long sec, nsec;
	realtime_now(&sec, &nsec);

	memset(out, 0, sizeof *out);
	out->st_dev = (__typeof__(out->st_dev))
		TAWC_MKDEV(proc_dev_major_cache, proc_dev_minor_cache);
	out->st_ino = (__typeof__(out->st_ino))shadow_ino(kind);
	out->st_mode = S_IFREG | 0444;
	out->st_nlink = 1;
	out->st_uid = 0;
	out->st_gid = 0;
	out->st_size = 0;
	out->st_blksize = 1024;
	out->st_blocks = 0;
	out->st_atim.tv_sec = sec; out->st_atim.tv_nsec = nsec;
	out->st_mtim.tv_sec = sec; out->st_mtim.tv_nsec = nsec;
	out->st_ctim.tv_sec = sec; out->st_ctim.tv_nsec = nsec;
	return 0;
}

long tawcroot_proc_shadow_statx(int kind, unsigned int mask,
				struct statx *out)
{
	if (kind <= TAWCROOT_PROC_SHADOW_NONE ||
	    kind > TAWCROOT_PROC_SHADOW_KIND_MAX)
		return TAWC_EINVAL;
	proc_dev_probe();
	long sec, nsec;
	realtime_now(&sec, &nsec);

	memset(out, 0, sizeof *out);
	out->stx_dev_major = proc_dev_major_cache;
	out->stx_dev_minor = proc_dev_minor_cache;
	out->stx_ino = shadow_ino(kind);
	out->stx_mode = (uint16_t)(S_IFREG | 0444);
	out->stx_nlink = 1;
	out->stx_uid = 0;
	out->stx_gid = 0;
	out->stx_size = 0;
	out->stx_blksize = 1024;
	out->stx_blocks = 0;
	out->stx_atime.tv_sec = sec; out->stx_atime.tv_nsec = (uint32_t)nsec;
	out->stx_mtime.tv_sec = sec; out->stx_mtime.tv_nsec = (uint32_t)nsec;
	out->stx_ctime.tv_sec = sec; out->stx_ctime.tv_nsec = (uint32_t)nsec;
	out->stx_mask = STATX_BASIC_STATS;
	/* Mount id: no backing fd for the synthetic file, but it claims to
	 * live on the procfs mount, so an O_PATH fd of /proc answers for
	 * it. Same reason the shm synthesizers fill one — systemd's
	 * chase() EUNATCHes without it. */
	if (mask & (STATX_MNT_ID | STATX_MNT_ID_UNIQUE)) {
		long pfd = tawc_openat(AT_FDCWD, "/proc",
				       O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
		if (pfd >= 0) {
			tawcroot_statx_fill_mnt_id((int)pfd, 0, mask, out);
			tawc_close((int)pfd);
		}
	}
	return 0;
}

long tawcroot_proc_shadow_access(int kind, int mode)
{
	if (kind <= TAWCROOT_PROC_SHADOW_NONE ||
	    kind > TAWCROOT_PROC_SHADOW_KIND_MAX)
		return TAWC_EINVAL;
	/* The shadows are 0444 regular files: F_OK and R_OK pass, any
	 * write or execute probe is -EACCES. faccessat carries no flags
	 * and faccessat2-with-flags is already -ENOSYS'd by the handler,
	 * so there is no NOFOLLOW variant to consider. */
	if (mode & (2 /*W_OK*/ | 1 /*X_OK*/)) return TAWC_EACCES;
	return 0;
}

/* ---- dynamic selinuxfs (class/<name> and rw transactions) -----------
 *
 * Host SELinux on strict devices (e.g. ColorOS 17) denies untrusted_app
 * access to /sys/fs/selinux/class/<c>/{index,perms} and the rw transaction
 * nodes (/sys/fs/selinux/{create,access,context,user}). Without them,
 * stock AOSP init logs "Unknown class property_service" and aborts in
 * ComputeContextFromExecutable ("Could not get process context") before
 * apexd-bootstrap or servicemanager can start.
 */

#define SELINUX_DYN_NONE            0
#define SELINUX_DYN_TX_CREATE       1
#define SELINUX_DYN_TX_ACCESS       2
#define SELINUX_DYN_TX_CONTEXT      3
#define SELINUX_DYN_TX_USER         4
#define SELINUX_DYN_CLASS_ROOT      5
#define SELINUX_DYN_CLASS_DIR       6
#define SELINUX_DYN_CLASS_INDEX     7
#define SELINUX_DYN_CLASS_PERMS     8
#define SELINUX_DYN_CLASS_PERM_FILE 9

static int selinux_eq_span(const char *a, size_t alen, const char *b)
{
	size_t i = 0;
	while (i < alen && b[i] && a[i] == b[i]) i++;
	return i == alen && b[i] == 0;
}

static unsigned int selinux_djb2(const char *s, size_t n)
{
	unsigned int h = 5381U;
	for (size_t i = 0; i < n; i++)
		h = ((h << 5) + h) + (unsigned char)s[i];
	return h;
}

static int valid_seg(const char *s, size_t n)
{
	if (!n) return 0;
	if (n == 1 && s[0] == '.') return 0;
	if (n == 2 && s[0] == '.' && s[1] == '.') return 0;
	return 1;
}

static int classify_selinux_dyn(const char *path,
				const char **leaf_out, size_t *leaf_len)
{
	*leaf_out = NULL;
	*leaf_len = 0;
	if (!path || !tawc_starts_with(path, "/sys/fs/selinux/"))
		return SELINUX_DYN_NONE;
	const char *rel = path + 16;
	if (tawc_streq(rel, "create"))  return SELINUX_DYN_TX_CREATE;
	if (tawc_streq(rel, "access"))  return SELINUX_DYN_TX_ACCESS;
	if (tawc_streq(rel, "context")) return SELINUX_DYN_TX_CONTEXT;
	if (tawc_streq(rel, "user"))    return SELINUX_DYN_TX_USER;

	if (!tawc_starts_with(rel, "class")) return SELINUX_DYN_NONE;
	rel += 5;
	if (*rel == 0 || (*rel == '/' && rel[1] == 0))
		return SELINUX_DYN_CLASS_ROOT;
	if (*rel != '/') return SELINUX_DYN_NONE;
	rel++;

	const char *cls = rel;
	size_t clen = 0;
	while (cls[clen] && cls[clen] != '/') clen++;
	if (!valid_seg(cls, clen)) return SELINUX_DYN_NONE;
	rel = cls + clen;
	if (*rel == 0 || (*rel == '/' && rel[1] == 0)) {
		*leaf_out = cls;
		*leaf_len = clen;
		return SELINUX_DYN_CLASS_DIR;
	}
	rel++;
	if (tawc_streq(rel, "index")) {
		*leaf_out = cls;
		*leaf_len = clen;
		return SELINUX_DYN_CLASS_INDEX;
	}
	if (tawc_streq(rel, "perms") || tawc_streq(rel, "perms/")) {
		*leaf_out = cls;
		*leaf_len = clen;
		return SELINUX_DYN_CLASS_PERMS;
	}
	if (!tawc_starts_with(rel, "perms/")) return SELINUX_DYN_NONE;
	rel += 6;
	if (tawc_streq(rel, ".")) {
		*leaf_out = cls;
		*leaf_len = clen;
		return SELINUX_DYN_CLASS_PERMS;
	}
	if (tawc_streq(rel, "..")) {
		*leaf_out = cls;
		*leaf_len = clen;
		return SELINUX_DYN_CLASS_DIR;
	}
	size_t plen = tawc_strlen(rel);
	for (size_t i = 0; i < plen; i++)
		if (rel[i] == '/') return SELINUX_DYN_NONE;
	if (!valid_seg(rel, plen)) return SELINUX_DYN_NONE;
	*leaf_out = rel;
	*leaf_len = plen;
	return SELINUX_DYN_CLASS_PERM_FILE;
}

static unsigned int selinux_class_index(const char *cls, size_t n)
{
	static const struct { const char *name; unsigned int idx; } known[] = {
		{ "filesystem",         5 },
		{ "file",               6 },
		{ "dir",                7 },
		{ "lnk_file",           9 },
		{ "chr_file",          10 },
		{ "blk_file",          11 },
		{ "sock_file",         12 },
		{ "fifo_file",         13 },
		{ "process",            2 },
		{ "capability",        30 },
		{ "capability2",       31 },
		{ "property_service",  80 },
		{ "service_manager",   81 },
		{ "hwservice_manager", 82 },
		{ "vndservice_manager",83 },
		{ "binder",            84 },
		{ "keystore_key",      85 },
		{ "keystore2_key",     86 },
		{ "zygote",            87 },
	};
	for (size_t i = 0; i < sizeof known / sizeof known[0]; i++) {
		if (selinux_eq_span(cls, n, known[i].name))
			return known[i].idx;
	}
	return 100U + (selinux_djb2(cls, n) % 4000U);
}

static const char *const selinux_common_perms[] = {
	"set", "find", "add", "list", "read", "write",
	"open", "execute", "getattr", "setattr", "create", "unlink",
	"rename", "transition", "sigchld", "call", "transfer", "get",
	"use", "lock", "ioctl", "map", "mounton", "append",
};

static unsigned int selinux_perm_bit(const char *perm, size_t n)
{
	for (size_t i = 0; i < sizeof selinux_common_perms / sizeof selinux_common_perms[0]; i++) {
		if (selinux_eq_span(perm, n, selinux_common_perms[i]))
			return (unsigned int)(i + 1U);
	}
	return 25U + (selinux_djb2(perm, n) % 7U);
}

static long memfd_uint(const char *name, unsigned int v)
{
	char buf[24];
	size_t pos = 0;
	if (tawc_str_append_dec(buf, sizeof buf, &pos, (long)v))
		return TAWC_EFAULT;
	return memfd_from_bytes(name, buf, pos);
}

static uint64_t selinux_perms_dev;
static uint64_t selinux_perms_ino;

static void ensure_guest_dev_dir(struct tawcroot_path_scratch *scratch)
{
	tawcroot_path_result dr = tawcroot_path_translate(
		"/dev", scratch->buf[1], TAWCROOT_PATH_SCRATCH_SIZE,
		TAWCROOT_PATH_PARENT_CREATE, TAWCROOT_PATH_INTENT_CREATE);
	if (!dr.err) {
		const char *dleaf = *scratch->buf[1] ? scratch->buf[1] : ".";
		(void)TAWC_RAW(TAWC_SYS_mkdirat, dr.base_fd, (long)dleaf, 0755,
			       0, 0, 0);
	}
}

static long open_selinux_stub_dir(int with_perms, int flags)
{
	TAWCROOT_PATH_SCRATCH_AUTO(scratch);
	const char *guest_dir = with_perms
		? "/dev/.tawc_selinux_perms" : "/dev/.tawc_selinux_empty";
	tawcroot_path_result r = tawcroot_path_translate(
		guest_dir, scratch->buf[0], TAWCROOT_PATH_SCRATCH_SIZE,
		TAWCROOT_PATH_PARENT_CREATE, TAWCROOT_PATH_INTENT_CREATE);
	if (r.err == TAWC_ENOENT) {
		ensure_guest_dev_dir(scratch);
		r = tawcroot_path_translate(
			guest_dir, scratch->buf[0], TAWCROOT_PATH_SCRATCH_SIZE,
			TAWCROOT_PATH_PARENT_CREATE,
			TAWCROOT_PATH_INTENT_CREATE);
	}
	if (r.err) return r.err;
	const char *leaf = *scratch->buf[0] ? scratch->buf[0] : ".";
	long m = TAWC_RAW(TAWC_SYS_mkdirat, r.base_fd, (long)leaf, 0755,
			  0, 0, 0);
	if (m == TAWC_ENOENT) {
		ensure_guest_dev_dir(scratch);
		m = TAWC_RAW(TAWC_SYS_mkdirat, r.base_fd, (long)leaf, 0755,
			     0, 0, 0);
	}
	if (m < 0 && m != TAWC_EEXIST) return m;
	long fd = tawc_openat(r.base_fd, leaf,
			      O_RDONLY | O_DIRECTORY | (flags & O_CLOEXEC), 0);
	if (fd < 0) return fd;
	if (with_perms) {
		struct stat st;
		if (TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0) == 0 &&
		    ((uint64_t)st.st_dev != __atomic_load_n(&selinux_perms_dev, __ATOMIC_ACQUIRE) ||
		     (uint64_t)st.st_ino != __atomic_load_n(&selinux_perms_ino, __ATOMIC_ACQUIRE))) {
			for (size_t i = 0;
			     i < sizeof selinux_common_perms / sizeof selinux_common_perms[0];
			     i++) {
				long pfd = tawc_openat((int)fd, selinux_common_perms[i],
						       O_WRONLY | O_CREAT | O_CLOEXEC,
						       0444);
				if (pfd >= 0) tawc_close((int)pfd);
			}
			__atomic_store_n(&selinux_perms_dev, (uint64_t)st.st_dev, __ATOMIC_RELEASE);
			__atomic_store_n(&selinux_perms_ino, (uint64_t)st.st_ino, __ATOMIC_RELEASE);
		}
	}
	return fd;
}

/* Per-process open transaction slots for /sys/fs/selinux/{create,access,context,user}. */
#define SELINUX_TX_SLOTS 32
struct selinux_tx_slot {
	int fd;
	int kind;
	uint64_t dev;
	uint64_t ino;
	size_t len;
	size_t off;
	char resp[256];
};
static struct selinux_tx_slot selinux_tx_slots[SELINUX_TX_SLOTS];

static long ensure_selinux_tx_traps(void)
{
	if (!(tawcroot_namespace.session & TAWC_NS_CG_WRITE_TRAP)) {
		long e = tawcroot_install_fd_floor_filter(TAWC_SYS_write, 0);
		if (e < 0) return e;
		tawcroot_namespace.session |= TAWC_NS_CG_WRITE_TRAP;
	}
	if (!(tawcroot_namespace.session & TAWC_NS_READ_TRAP)) {
		long e = tawcroot_install_fd_floor_filter(TAWC_SYS_read, 0);
		if (e < 0) return e;
		tawcroot_namespace.session |= TAWC_NS_READ_TRAP;
	}
	return 0;
}

static long open_selinux_tx(int kind, int flags)
{
	long e = ensure_selinux_tx_traps();
	if (e < 0) return e;
	long mfd = tawc_memfd_create("tawcroot-selinux-tx", 1U);
	if (mfd < 0) return mfd;
	long hi = tawc_fcntl((int)mfd,
			     (flags & O_CLOEXEC) ? F_DUPFD_CLOEXEC : F_DUPFD,
			     TAWCROOT_RESERVED_FD_BASE);
	tawc_close((int)mfd);
	if (hi < 0) return hi;

	struct stat st;
	if (TAWC_RAW(TAWC_SYS_fstat, hi, (long)&st, 0, 0, 0, 0) < 0) {
		tawc_close((int)hi);
		return TAWC_EIO;
	}
	for (size_t i = 0; i < SELINUX_TX_SLOTS; i++) {
		int cur = __atomic_load_n(&selinux_tx_slots[i].fd, __ATOMIC_ACQUIRE);
		if (cur == -1) continue;
		if (cur > 0) {
			struct stat old;
			if (TAWC_RAW(TAWC_SYS_fstat, cur, (long)&old, 0, 0, 0, 0) == 0 &&
			    (uint64_t)old.st_dev == selinux_tx_slots[i].dev &&
			    (uint64_t)old.st_ino == selinux_tx_slots[i].ino)
				continue;
		}
		if (!__atomic_compare_exchange_n(&selinux_tx_slots[i].fd, &cur, -1, 0,
						 __ATOMIC_ACQ_REL, __ATOMIC_RELAXED))
			continue;
		selinux_tx_slots[i].kind = kind;
		selinux_tx_slots[i].dev = (uint64_t)st.st_dev;
		selinux_tx_slots[i].ino = (uint64_t)st.st_ino;
		selinux_tx_slots[i].len = 0;
		selinux_tx_slots[i].off = 0;
		selinux_tx_slots[i].resp[0] = 0;
		__atomic_store_n(&selinux_tx_slots[i].fd, (int)hi, __ATOMIC_RELEASE);
		return hi;
	}
	tawc_close((int)hi);
	return TAWC_EMFILE;
}

static struct selinux_tx_slot *find_selinux_tx(int fd)
{
	if (fd < TAWCROOT_RESERVED_FD_BASE ||
	    !(tawcroot_namespace.session & TAWC_NS_INIT_SESSION))
		return NULL;
	struct stat st;
	if (TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0) < 0)
		return NULL;
	for (size_t i = 0; i < SELINUX_TX_SLOTS; i++) {
		int cur = __atomic_load_n(&selinux_tx_slots[i].fd, __ATOMIC_ACQUIRE);
		if (cur == fd &&
		    selinux_tx_slots[i].dev == (uint64_t)st.st_dev &&
		    selinux_tx_slots[i].ino == (uint64_t)st.st_ino)
			return &selinux_tx_slots[i];
	}
	return NULL;
}

/* Parse `<scon> <tcon> <class>` and synthesize a transitioned domain context
 * (distinct from `scon`, because init rejects unchanged process domains in
 * ComputeContextFromExecutable). */
static void compute_create_reply(const char *req, char *out, size_t cap)
{
	const char *p = req;
	while (*p == ' ' || *p == '\t') p++;
	const char *scon = p;
	while (*p && *p != ' ' && *p != '\t' && *p != '\n') p++;
	size_t slen = (size_t)(p - scon);

	while (*p == ' ' || *p == '\t') p++;
	const char *tcon = p;
	while (*p && *p != ' ' && *p != '\t' && *p != '\n') p++;
	size_t tlen = (size_t)(p - tcon);

	const char *user = NULL, *type = NULL, *mls = NULL;
	size_t ulen = 0, tylen = 0, mlen = 0;
	/* Locate `<user>:<role>:<type>[:<mls>]` in tcon. */
	size_t colons[3] = { 0, 0, 0 };
	int nc = 0;
	for (size_t i = 0; i < tlen && nc < 3; i++) {
		if (tcon[i] == ':') colons[nc++] = i;
	}
	if (nc >= 2) {
		user = tcon;
		ulen = colons[0];
		type = tcon + colons[1] + 1;
		size_t tend = (nc >= 3) ? colons[2] : tlen;
		tylen = tend - (colons[1] + 1);
		if (nc >= 3) {
			mls = tcon + colons[2];
			mlen = tlen - colons[2];
		}
		if (tylen > 5 && selinux_eq_span(type + tylen - 5, 5, "_exec"))
			tylen -= 5;
	}

	out[0] = 0;
	size_t pos = 0;
	if (user && ulen > 0 && type && tylen > 0 &&
	    pos + ulen + 3 + tylen + (mlen ? mlen : 3) < cap) {
		memcpy(out + pos, user, ulen); pos += ulen;
		memcpy(out + pos, ":r:", 3);   pos += 3;
		memcpy(out + pos, type, tylen); pos += tylen;
		if (mlen > 0) {
			memcpy(out + pos, mls, mlen); pos += mlen;
		} else {
			memcpy(out + pos, ":s0", 3); pos += 3;
		}
		out[pos] = 0;
	}
	if (!pos || selinux_eq_span(scon, slen, out)) {
		const char *fb = selinux_eq_span(scon, slen, "u:r:vos_domain:s0")
			? "u:r:vos_service:s0" : "u:r:vos_domain:s0";
		(void)tawc_str_copy(out, cap, fb);
	}
}

static int has_colon(const char *s, size_t n)
{
	for (size_t i = 0; i < n; i++)
		if (s[i] == ':') return 1;
	return 0;
}

__attribute__((noinline))
static long apply_selinux_tx_write(struct selinux_tx_slot *slot,
				   const void *buf, size_t len)
{
	char req[384];
	size_t n = len < sizeof req - 1 ? len : sizeof req - 1;
	if (n && tawc_copy_from_guest(req, n, buf) < 0)
		return TAWC_EFAULT;
	req[n] = 0;
	size_t slen = n;
	while (slen > 0 && (req[slen - 1] == 0 || req[slen - 1] == '\n' ||
			    req[slen - 1] == ' '))
		slen--;
	req[slen] = 0;

	if (slot->kind == SELINUX_DYN_TX_ACCESS) {
		(void)tawc_str_copy(slot->resp, sizeof slot->resp,
				     "ffffffff ffffffff 0 ffffffff 0 0");
	} else if (slot->kind == SELINUX_DYN_TX_CREATE) {
		compute_create_reply(req, slot->resp, sizeof slot->resp);
	} else if (slot->kind == SELINUX_DYN_TX_CONTEXT) {
		if (!has_colon(req, slen)) return TAWC_EINVAL;
		(void)tawc_str_copy(slot->resp, sizeof slot->resp, req);
	} else if (slot->kind == SELINUX_DYN_TX_USER) {
		(void)tawc_str_copy(slot->resp, sizeof slot->resp, "u:r:vos_domain:s0");
	} else {
		return TAWC_EINVAL;
	}
	slot->len = tawc_strlen(slot->resp);
	slot->off = 0;
	return (long)len;
}

long tawcroot_selinux_open(const char *path, int flags)
{
	if (!(tawcroot_namespace.session & TAWC_NS_INIT_SESSION) ||
	    (flags & O_PATH))
		return TAWC_ENOSYS;
	const char *leaf;
	size_t llen;
	int kind = classify_selinux_dyn(path, &leaf, &llen);
	if (kind == SELINUX_DYN_NONE) return TAWC_ENOSYS;

	if (kind == SELINUX_DYN_CLASS_ROOT || kind == SELINUX_DYN_CLASS_DIR ||
	    kind == SELINUX_DYN_CLASS_PERMS) {
		if ((flags & O_ACCMODE) != O_RDONLY) return TAWC_EACCES;
		return open_selinux_stub_dir(kind == SELINUX_DYN_CLASS_PERMS, flags);
	}
	if (flags & O_DIRECTORY) return TAWC_ENOTDIR;
	if (kind == SELINUX_DYN_CLASS_INDEX) {
		if ((flags & O_ACCMODE) != O_RDONLY) return TAWC_EACCES;
		return memfd_uint("tawcroot-selinux-class-index",
				  selinux_class_index(leaf, llen));
	}
	if (kind == SELINUX_DYN_CLASS_PERM_FILE) {
		if ((flags & O_ACCMODE) != O_RDONLY) return TAWC_EACCES;
		return memfd_uint("tawcroot-selinux-class-perm",
				  selinux_perm_bit(leaf, llen));
	}
	return open_selinux_tx(kind, flags);
}

static int selinux_dyn_is_dir(int kind)
{
	return kind == SELINUX_DYN_CLASS_ROOT ||
	       kind == SELINUX_DYN_CLASS_DIR ||
	       kind == SELINUX_DYN_CLASS_PERMS;
}

static int selinux_dyn_mode(int kind)
{
	if (selinux_dyn_is_dir(kind)) return S_IFDIR | 0555;
	if (kind >= SELINUX_DYN_TX_CREATE && kind <= SELINUX_DYN_TX_USER)
		return S_IFREG | 0666;
	return S_IFREG | 0444;
}

long tawcroot_selinux_stat(const char *path, struct stat *out)
{
	if (!(tawcroot_namespace.session & TAWC_NS_INIT_SESSION))
		return TAWC_ENOSYS;
	const char *leaf;
	size_t llen;
	int kind = classify_selinux_dyn(path, &leaf, &llen);
	if (kind == SELINUX_DYN_NONE) return TAWC_ENOSYS;

	long r = tawcroot_proc_shadow_stat(TAWCROOT_PROC_SHADOW_SELINUX_ENFORCE, out);
	if (r < 0) return r;
	out->st_ino = (__typeof__(out->st_ino))(
		0x7a77c0010000UL + (unsigned long)kind +
		(leaf ? (unsigned long)(selinux_djb2(leaf, llen) & 0xffffU) * 16UL : 0UL));
	out->st_mode = (__typeof__(out->st_mode))selinux_dyn_mode(kind);
	out->st_nlink = selinux_dyn_is_dir(kind) ? 2 : 1;
	return 0;
}

long tawcroot_selinux_statx(const char *path, unsigned int mask,
			    struct statx *out)
{
	if (!(tawcroot_namespace.session & TAWC_NS_INIT_SESSION))
		return TAWC_ENOSYS;
	const char *leaf;
	size_t llen;
	int kind = classify_selinux_dyn(path, &leaf, &llen);
	if (kind == SELINUX_DYN_NONE) return TAWC_ENOSYS;

	long r = tawcroot_proc_shadow_statx(TAWCROOT_PROC_SHADOW_SELINUX_ENFORCE,
					    mask, out);
	if (r < 0) return r;
	out->stx_ino = 0x7a77c0010000ULL + (unsigned long long)kind +
		(leaf ? (unsigned long long)(selinux_djb2(leaf, llen) & 0xffffU) * 16ULL : 0ULL);
	out->stx_mode = (uint16_t)selinux_dyn_mode(kind);
	out->stx_nlink = selinux_dyn_is_dir(kind) ? 2 : 1;
	return 0;
}

long tawcroot_selinux_access(const char *path, int mode)
{
	if (!(tawcroot_namespace.session & TAWC_NS_INIT_SESSION))
		return TAWC_ENOSYS;
	const char *leaf;
	size_t llen;
	int kind = classify_selinux_dyn(path, &leaf, &llen);
	if (kind == SELINUX_DYN_NONE) return TAWC_ENOSYS;
	if (selinux_dyn_is_dir(kind))
		return (mode & 2 /*W_OK*/) ? TAWC_EACCES : 0;
	if (kind >= SELINUX_DYN_TX_CREATE && kind <= SELINUX_DYN_TX_USER)
		return (mode & 1 /*X_OK*/) ? TAWC_EACCES : 0;
	return (mode & (2 /*W_OK*/ | 1 /*X_OK*/)) ? TAWC_EACCES : 0;
}

long tawcroot_selinux_write(int fd, const void *buf, size_t len)
{
	struct selinux_tx_slot *slot = find_selinux_tx(fd);
	if (!slot) return TAWC_ENOSYS;
	return apply_selinux_tx_write(slot, buf, len);
}

long tawcroot_selinux_read(int fd, void *buf, size_t len)
{
	struct selinux_tx_slot *slot = find_selinux_tx(fd);
	if (!slot) return TAWC_ENOSYS;
	size_t avail = slot->off < slot->len ? slot->len - slot->off : 0;
	size_t n = len < avail ? len : avail;
	if (n > 0 && tawc_copy_to_guest(buf, slot->resp + slot->off, n) < 0)
		return TAWC_EFAULT;
	slot->off += n;
	return (long)n;
}
