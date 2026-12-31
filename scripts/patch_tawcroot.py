"""VOS patch for tawcroot (Wayondroid a45f80b): hide dead entries from a process's own fd listing.

On HyperOS 3 (Redmi Note 14 Pro+) every guest process lists an fd 4 in /proc/self/fd that
neither fstat nor readlink can reach. Zygote's FileDescriptorTable aborts on it
("JNI FatalError called: (system_server) Unable to stat 4"), so system_server never starts.
An fd listing should only name fds the caller can use, so entries of the caller's own fd
directory that fstat rejects are dropped, the same way tawcroot already hides its reserved fds.
"""
import os
import sys

path = sys.argv[1]
s = open(path, encoding="utf-8").read()

if "nb_drop_dead_fds" not in s:
    helpers = r'''
/* VOS: entries of the caller's OWN fd directory that fstat cannot
 * reach are dropped from the listing. HyperOS 3 shows every guest a
 * phantom fd 4 that fstat and readlink both reject; zygote's fd table
 * check aborts on it ("Unable to stat 4") before system_server forks.
 * Only own-process listings are touched: another process's fd numbers
 * mean nothing to our fstat. */
static int nb_is_own_fd_dir(const char *link, long n)
{
	if (n == 13 && tawc_starts_with(link, "/proc/self/fd")) return 1;
	if (n < 10 || !tawc_starts_with(link, "/proc/")) return 0;
	long pid = 0;
	long i = 6;
	while (i < n && link[i] >= '0' && link[i] <= '9') {
		pid = pid * 10 + (link[i] - '0');
		i++;
	}
	if (i == 6 || i + 3 != n) return 0;
	if (link[i] != '/' || link[i + 1] != 'f' || link[i + 2] != 'd') return 0;
	return pid == TAWC_RAW(TAWC_SYS_getpid, 0, 0, 0, 0, 0, 0);
}

static long nb_drop_dead_fds(void *buf, long n)
{
	unsigned char *p = (unsigned char *)buf;
	long out = 0, in = 0;
	while (in < n) {
		unsigned short reclen;
		__builtin_memcpy(&reclen, p + in + 16, 2);
		if (reclen < 20 || in + (long)reclen > n)
			return out == in ? n : out;
		int has_nul = 0;
		for (long k = 19; k < (long)reclen; k++) {
			if (p[in + k] == 0) { has_nul = 1; break; }
		}
		if (!has_nul) return out == in ? n : out;
		int keep = 1;
		int fd;
		if (tawcroot_dirent_filter_dname_to_fd((const char *)(p + in + 19), &fd)) {
			struct stat st;
			if (TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0) < 0)
				keep = 0;
		}
		if (keep) {
			if (out != in) __builtin_memmove(p + out, p + in, reclen);
			out += reclen;
		}
		in += reclen;
	}
	return out;
}
'''

    old_loop = '''	for (;;) {
		long compacted = tawcroot_dirent_filter_compact(
			buf, n, tawcroot_reserved_fds,
			tawcroot_n_reserved_fds);
		if (compacted > 0) return compacted;'''
    new_loop = '''	int nb_own = nb_is_own_fd_dir(proc_link, ln);
	for (;;) {
		long compacted = tawcroot_dirent_filter_compact(
			buf, n, tawcroot_reserved_fds,
			tawcroot_n_reserved_fds);
		if (nb_own && compacted > 0) compacted = nb_drop_dead_fds(buf, compacted);
		if (compacted > 0) return compacted;'''
    if old_loop not in s:
        raise SystemExit("getdents loop not found")
    s = s.replace(old_loop, new_loop)

    idx = s.index(new_loop)
    func_start = s.rfind("\nstatic long ", 0, idx)
    if func_start < 0:
        raise SystemExit("handler start not found")
    s = s[:func_start] + "\n" + helpers + s[func_start:]
    open(path, "w", encoding="utf-8").write(s)
    print("patched", path)

tawc_root = os.path.dirname(os.path.dirname(os.path.abspath(path)))


def replace_once(rel_path, old, new, sentinel):
    p = os.path.join(tawc_root, rel_path)
    text = open(p, encoding="utf-8").read()
    if sentinel in text:
        return
    if old not in text:
        raise SystemExit(f"{sentinel}: target not found in {rel_path}")
    open(p, "w", encoding="utf-8").write(text.replace(old, new, 1))
    print("patched", p)


replace_once(
    "include/binder.h",
    "#include <stddef.h>\n#include <ucontext.h>\n\nlong tawcroot_binder_open(int dirfd, const char *path, int flags);\nlong tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc);",
    "#include <stddef.h>\n#include <stdint.h>\n#include <ucontext.h>\n\nlong tawcroot_binder_open(int dirfd, const char *path, int flags);\nlong tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc);\nlong tawcroot_binder_ioctl_fast(int fd, unsigned int cmd, long arg, int has_mask, uint64_t guest_mask);",
    "tawcroot_binder_ioctl_fast",
)

replace_once(
    "src/binder.c",
    "static long round_trip(struct thread_slot *t, int nsend, int *nfds, ucontext_t *uc)\n{\n\tint *fds = (int *)(t->stage + SCRATCH_FDS);\n\tstruct bw_msg m = { .magic = BW_MAGIC, .type = BW_GO, .nfds = (uint32_t)nsend };\n\tlong rv = send_msg(t->sock, &m, (const int *)(t->stage + SCRATCH_FDS), nsend);\n\tif (rv) return rv;\n\tint cancelled = 0;\n\tfor (;;) {\n\t\tstruct k_pollfd pf[2] = { { t->sock, POLLIN_, 0 }, { -1, POLLIN_, 0 } };\n\t\tif (uc && !cancelled) {\n\t\t\tuint64_t mask = ~*(uint64_t *)&uc->uc_sigmask;",
    "static long round_trip_mask(struct thread_slot *t, int nsend, int *nfds, int has_mask, uint64_t guest_mask)\n{\n\tint *fds = (int *)(t->stage + SCRATCH_FDS);\n\tstruct bw_msg m = { .magic = BW_MAGIC, .type = BW_GO, .nfds = (uint32_t)nsend };\n\tlong rv = send_msg(t->sock, &m, (const int *)(t->stage + SCRATCH_FDS), nsend);\n\tif (rv) return rv;\n\tint cancelled = 0;\n\tfor (;;) {\n\t\tstruct k_pollfd pf[2] = { { t->sock, POLLIN_, 0 }, { -1, POLLIN_, 0 } };\n\t\tif (has_mask && !cancelled) {\n\t\t\tuint64_t mask = ~guest_mask;",
    "round_trip_mask(",
)

replace_once(
    "src/binder.c",
    "static long write_read(struct binder_slot *s, struct thread_slot *t, long arg, ucontext_t *uc)",
    "static long write_read_mask(struct binder_slot *s, struct thread_slot *t, long arg, int has_mask, uint64_t guest_mask)",
    "write_read_mask(",
)

replace_once(
    "src/binder.c",
    "\tlong rv = round_trip(t, nsend, &nfds, uc);",
    "\tlong rv = round_trip_mask(t, nsend, &nfds, has_mask, guest_mask);",
    "round_trip_mask(t, nsend",
)

replace_once(
    "src/binder.c",
    "\tlong rv = round_trip(t, 0, &nfds, 0);",
    "\tlong rv = round_trip_mask(t, 0, &nfds, 0, 0);",
    "round_trip_mask(t, 0",
)

replace_once(
    "src/binder.c",
    "long tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc)\n{\n\tif (_IOC_TYPE(cmd) != 'b') return TAWC_ENOSYS;\n\tstruct binder_slot *s = find_binder(fd);\n\tif (!s) return TAWC_ENOSYS;\n\t/* A forked child shares the fd but not the binder process. */\n\tif (s->owner != self_pid()) return TAWC_EINVAL;\n\tif (cmd == BINDER_VERSION) {\n\t\tstruct binder_version v = { BINDER_CURRENT_PROTOCOL_VERSION };\n\t\treturn tawc_copy_to_guest((void *)arg, &v, sizeof v) ? TAWC_EFAULT : 0;\n\t}\n\tif (cmd == BINDER_THREAD_EXIT) {\n\t\tdrop_thread(s);\n\t\treturn 0;\n\t}\n\tstruct thread_slot *t = get_thread(s);\n\tif (!t) return TAWC_ENOMEM;\n\tif (cmd == BINDER_WRITE_READ) return write_read(s, t, arg, uc);\n\treturn plain_ioctl(s, t, cmd, arg);\n}",
    "long tawcroot_binder_ioctl_fast(int fd, unsigned int cmd, long arg, int has_mask, uint64_t guest_mask)\n{\n\tif (_IOC_TYPE(cmd) != 'b') return TAWC_ENOSYS;\n\tstruct binder_slot *s = find_binder(fd);\n\tif (!s) return TAWC_ENOSYS;\n\t/* A forked child shares the fd but not the binder process. */\n\tif (s->owner != self_pid()) return TAWC_EINVAL;\n\tif (cmd == BINDER_VERSION) {\n\t\tstruct binder_version v = { BINDER_CURRENT_PROTOCOL_VERSION };\n\t\treturn tawc_copy_to_guest((void *)arg, &v, sizeof v) ? TAWC_EFAULT : 0;\n\t}\n\tif (cmd == BINDER_THREAD_EXIT) {\n\t\tdrop_thread(s);\n\t\treturn 0;\n\t}\n\tstruct thread_slot *t = get_thread(s);\n\tif (!t) return TAWC_ENOMEM;\n\tif (cmd == BINDER_WRITE_READ) return write_read_mask(s, t, arg, has_mask, guest_mask);\n\treturn plain_ioctl(s, t, cmd, arg);\n}\n\nlong tawcroot_binder_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc)\n{\n\treturn tawcroot_binder_ioctl_fast(fd, cmd, arg, uc != 0, uc ? *(const uint64_t *)&uc->uc_sigmask : 0);\n}",
    "tawcroot_binder_ioctl_fast(",
)

replace_once(
    "src/fastpath.c",
    "#include \"arch.h\"\n#include \"chroot.h\"\n#include \"fastpath.h\"",
    "#include \"arch.h\"\n#include \"binder.h\"\n#include \"blocking.h\"\n#include \"chroot.h\"\n#include \"errno_neg.h\"\n#include \"fastpath.h\"\n#include \"fdtab.h\"",
    "\"binder.h\"",
)

replace_once(
    "src/fastpath.c",
    "#define FP_MIN_TRAPS   64",
    "#define FP_MIN_TRAPS   8",
    "#define FP_MIN_TRAPS   8",
)

replace_once(
    "src/fastpath.c",
    "\tcase TAWC_SYS_readlinkat: case TAWC_SYS_faccessat:\n\tcase TAWC_SYS_faccessat2: case TAWC_SYS_getdents64:\n\tcase TAWC_SYS_getcwd:\n\t\treturn 1;",
    "\tcase TAWC_SYS_readlinkat: case TAWC_SYS_faccessat:\n\tcase TAWC_SYS_faccessat2: case TAWC_SYS_getdents64:\n\tcase TAWC_SYS_getcwd:\n\tcase TAWC_SYS_ioctl:\n\tcase TAWC_SYS_sendto: case TAWC_SYS_sendmsg:\n\t\treturn 1;",
    "TAWC_SYS_sendmsg",
)

replace_once(
    "src/fastpath.c",
    "\tlong rv;\n\tfor (;;) {\n\t\trv = tawcroot_fs_sync();\n\t\tif (!rv) {\n\t\t\tif (nr == TAWC_SYS_ioctl && a >= TAWCROOT_RESERVED_FD_BASE) {\n#if TAWCROOT_FASTPATH == 1\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, mask, mask ? old : 0);\n#else\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, 0, 0);\n#endif\n\t\t\t\tif (rv == TAWC_ENOSYS) rv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t} else {\n\t\t\t\trv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t}\n\t\t}\n\t\tif (rv != TAWC_ERESTARTSYS) break;\n#if TAWCROOT_FASTPATH == 1\n\t\tif (!mask) break;\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&old, 0, 8, 0, 0);\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&all, (long)&old, 8, 0, 0);\n#else\n\t\tbreak;\n#endif\n\t}",
    "\tlong rv;\n\tfor (;;) {\n\t\trv = tawcroot_fs_sync();\n\t\tif (!rv) {\n\t\t\tif (nr == TAWC_SYS_ioctl && a >= TAWCROOT_RESERVED_FD_BASE) {\n#if TAWCROOT_FASTPATH == 1\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, mask, mask ? old : 0);\n#else\n\t\t\t\trv = tawcroot_binder_ioctl_fast((int)a, (unsigned int)b, c, 0, 0);\n#endif\n\t\t\t\tif (rv == TAWC_ENOSYS) rv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t} else {\n\t\t\t\trv = tawcroot_dispatch_call(&args, NULL);\n\t\t\t}\n\t\t}\n\t\tif (rv != TAWC_ERESTARTSYS) break;\n#if TAWCROOT_FASTPATH == 1\n\t\tif (!mask) break;\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&old, 0, 8, 0, 0);\n\t\tTAWC_RAW(TAWC_SYS_rt_sigprocmask, SIG_SETMASK, (long)&all, (long)&old, 8, 0, 0);\n#else\n\t\tbreak;\n#endif\n\t}",
    "tawcroot_binder_ioctl_fast",
)

replace_once(
    "src/fastpath.c",
    "long tawcroot_fast_entry(long a, long b, long c, long d, long e, long f,\n\t\t\t long nr)\n{",
    "static inline long nb_fast_direct(long a, long b, long c, long d, long e, long f, long nr, long *out)\n{\n\tif (a >= TAWCROOT_RESERVED_FD_BASE) return 0;\n\tif (nr == TAWC_SYS_sendmsg && b != 0) {\n\t\tstruct {\n\t\t\tuint64_t msg_name;\n\t\t\tuint32_t msg_namelen, _pad;\n\t\t\tuint64_t msg_iov, msg_iovlen, msg_control, msg_controllen;\n\t\t\tint32_t msg_flags;\n\t\t\tuint32_t _pad2;\n\t\t} mh;\n\t\tif (tawc_copy_from_guest(&mh, sizeof mh, (const void *)(uintptr_t)b) == 0 &&\n\t\t    (mh.msg_name == 0 || mh.msg_namelen == 0) && mh.msg_controllen < 28) {\n\t\t\t*out = TAWC_RAW(TAWC_SYS_sendmsg, a, b, c, 0, 0, 0);\n\t\t\treturn 1;\n\t\t}\n\t} else if (nr == TAWC_SYS_sendto && (e == 0 || f <= 0)) {\n\t\t*out = TAWC_RAW(TAWC_SYS_sendto, a, b, c, d, 0, 0);\n\t\treturn 1;\n\t} else if (nr == TAWC_SYS_ioctl) {\n\t\tuint32_t tp = ((uint32_t)b >> 8) & 0xffu;\n\t\tif (tp != 0x89u && tp != 'E' && tp != 'T') {\n\t\t\t*out = TAWC_RAW(TAWC_SYS_ioctl, a, b, c, d, e, f);\n\t\t\treturn 1;\n\t\t}\n\t}\n\treturn 0;\n}\n\nlong tawcroot_fast_entry(long a, long b, long c, long d, long e, long f,\n\t\t\t long nr)\n{\n\tlong nb_rv;\n\tif (nb_fast_direct(a, b, c, d, e, f, nr, &nb_rv)) return nb_rv;",
    "nb_fast_direct",
)

# ---- Droidmony-inspired C enhancements ----
# 1. Syscall numbers for setpriority & sched_setscheduler (aarch64 + x86_64)
replace_once(
    "include/sysnr.h",
    "# define TAWC_SYS_madvise          233",
    "# define TAWC_SYS_madvise          233\n# define TAWC_SYS_setpriority      140\n# define TAWC_SYS_sched_setscheduler 119",
    "TAWC_SYS_setpriority",
)
replace_once(
    "include/sysnr.h",
    "# define TAWC_SYS_madvise           28",
    "# define TAWC_SYS_madvise           28\n# define TAWC_SYS_setpriority      141\n# define TAWC_SYS_sched_setscheduler 144",
    "TAWC_SYS_setpriority      141",
)

# 2. Persistent security.sehash -> user.vos.sehash xattr remapping in syscalls_fs.c.
#    Without storing sehash, libselinux/restorecon re-labels all of /data on every boot.
replace_once(
    "src/syscalls_fs.c",
    "\tif (tawc_streq(name, \"security.selinux\"))\n\t\treturn args->d > 0 && args->d < 256 && !(args->e & ~3L) && args->e != 3\n\t\t\t? 0 : result;",
    "\tif (tawc_streq(name, \"security.selinux\"))\n\t\treturn args->d > 0 && args->d < 256 && !(args->e & ~3L) && args->e != 3\n\t\t\t? 0 : result;\n\tif (tawc_streq(name, \"security.sehash\") || tawc_streq(name, \"user.vos.sehash\"))\n\t\treturn !(args->e & ~3L) && args->e != 3 ? 0 : result;",
    "user.vos.sehash",
)
replace_once(
    "src/syscalls_fs.c",
    "static long capability_metadata(long result, const tawcroot_syscall_args *args)",
    "/* Droidmony-inspired: persist SELinux restorecon directory hashes under\n * user.vos.sehash so repeat boots skip walking and re-labeling /data. */\nstatic long vos_xattr_name(long guest_name_arg)\n{\n\tif (!guest_name_arg) return guest_name_arg;\n\tchar xname[32];\n\tif (tawc_copy_string_from_guest(xname, sizeof xname, (void *)(uintptr_t)guest_name_arg) < 0)\n\t\treturn guest_name_arg;\n\tif (tawc_streq(xname, \"security.sehash\"))\n\t\treturn (long)\"user.vos.sehash\";\n\treturn guest_name_arg;\n}\n\nstatic long capability_metadata(long result, const tawcroot_syscall_args *args)",
    "vos_xattr_name(",
)
replace_once(
    "src/syscalls_fs.c",
    "\tlong result = TAWC_RAW(sysnr, (long)host_path,                            \\\n\t\t\targs->b, args->c, args->d,                         \\\n\t\t\t(narg) > 4 ? args->e : 0,                          \\\n\t\t\t(narg) > 5 ? args->f : 0);                         \\",
    "\tlong xname_arg = ((sysnr) == TAWC_SYS_listxattr || (sysnr) == TAWC_SYS_llistxattr) \\\n\t\t? args->b : vos_xattr_name(args->b);                               \\\n\tlong result = TAWC_RAW(sysnr, (long)host_path,                            \\\n\t\t\txname_arg, args->c, args->d,                       \\\n\t\t\t(narg) > 4 ? args->e : 0,                          \\\n\t\t\t(narg) > 5 ? args->f : 0);                         \\",
    "xname_arg",
)
replace_once(
    "src/syscalls_fs.c",
    "\tlong result = TAWC_RAW(TAWC_SYS_fsetxattr, args->a, args->b, args->c,\n\t\t\targs->d, args->e, 0);",
    "\tlong result = TAWC_RAW(TAWC_SYS_fsetxattr, args->a, vos_xattr_name(args->b), args->c,\n\t\t\targs->d, args->e, 0);",
    "fsetxattr, args->a, vos_xattr_name",
)
replace_once(
    "src/syscalls_fs.c",
    "\treturn TAWC_RAW(TAWC_SYS_fremovexattr, args->a, args->b, 0, 0, 0, 0);",
    "\treturn TAWC_RAW(TAWC_SYS_fremovexattr, args->a, vos_xattr_name(args->b), 0, 0, 0, 0);",
    "fremovexattr, args->a, vos_xattr_name",
)

# 3. Priority clamping & RT-denial nice fallback in syscalls_control.c
#    Prevents guest init/services from starving host UI/compositor/audio at nice -20.
replace_once(
    "src/syscalls_control.c",
    "#include \"dispatch.h\"",
    "#include \"dispatch.h\"\n#include \"identity.h\"",
    "#include \"identity.h\"",
)
replace_once(
    "src/syscalls_control.c",
    "void tawcroot_control_register(void)\n{",
    "/* Droidmony-inspired: clamp extreme guest nice values so background services\n * and apps do not starve SurfaceFlinger/audio/UI threads on the host kernel. */\nstatic long handle_setpriority(const tawcroot_syscall_args *args, ucontext_t *uc)\n{\n\t(void)uc;\n\tlong prio = (int)args->c;\n\tif (prio < -15)\n\t\tprio = tawcroot_identity_euid() >= 10000 ? -10 : -5;\n\treturn TAWC_RAW(TAWC_SYS_setpriority, args->a, args->b, prio, 0, 0, 0);\n}\n\nstatic long handle_sched_setscheduler(const tawcroot_syscall_args *args, ucontext_t *uc)\n{\n\t(void)uc;\n\tlong policy = args->b & 0xffL;\n\tlong rv = TAWC_RAW(TAWC_SYS_sched_setscheduler, args->a, args->b, args->c, 0, 0, 0);\n\tif ((rv == TAWC_EPERM || rv == TAWC_EACCES) && (policy == 1 || policy == 2)) {\n\t\tTAWC_RAW(TAWC_SYS_setpriority, 0 /* PRIO_PROCESS */, args->a, -15, 0, 0, 0);\n\t\treturn 0;\n\t}\n\treturn rv;\n}\n\nvoid tawcroot_control_register(void)\n{",
    "handle_setpriority(",
)
replace_once(
    "src/syscalls_control.c",
    "\ttawcroot_dispatch_install(TAWC_SYS_setns,           handle_setns);\n}",
    "\ttawcroot_dispatch_install(TAWC_SYS_setns,           handle_setns);\n\ttawcroot_dispatch_install(TAWC_SYS_setpriority,     handle_setpriority);\n\ttawcroot_dispatch_install(TAWC_SYS_sched_setscheduler, handle_sched_setscheduler);\n}",
    "dispatch_install(TAWC_SYS_setpriority",
)
replace_once(
    "include/sysnr.h",
    "# define TAWC_SYS_sched_setscheduler 119",
    "# define TAWC_SYS_sched_setscheduler 119\n# define TAWC_SYS_sched_setaffinity 122",
    "TAWC_SYS_sched_setaffinity",
)
replace_once(
    "include/sysnr.h",
    "# define TAWC_SYS_sched_setscheduler 144",
    "# define TAWC_SYS_sched_setscheduler 144\n# define TAWC_SYS_sched_setaffinity 203",
    "TAWC_SYS_sched_setaffinity 203",
)

# 4. Un-pin CPU affinity at top-level container start (Droidmony how-it-works.md).
#    Some Android OEMs pin newly launched app processes to a subset of cores,
#    slowing boot and forcing every guest child to stay restricted.
replace_once(
    "src/main.c",
    "\tenum tawcroot_entry entry = classify_entry(argc, argv);\n\tif (entry == ENTRY_EXEC_CHILD) tawcroot_stats_main_entered();",
    "\tenum tawcroot_entry entry = classify_entry(argc, argv);\n\tif (entry == ENTRY_EXEC_CHILD) {\n\t\ttawcroot_stats_main_entered();\n\t} else {\n\t\tunsigned long vos_all_cpus[16];\n\t\tfor (size_t i = 0; i < 16; i++) vos_all_cpus[i] = ~0UL;\n\t\t(void)TAWC_RAW(TAWC_SYS_sched_setaffinity, 0, sizeof vos_all_cpus, (long)vos_all_cpus, 0, 0, 0);\n\t}",
    "vos_all_cpus",
)

# 5. Guest reboot(2) / poweroff / halt signal handling (Droidmony runtime/sys.cc).
#    Exit codes: 42 = restart, 43 = shutdown/poweroff/halt.
replace_once(
    "include/sysnr.h",
    "# define TAWC_SYS_sched_setaffinity 122",
    "# define TAWC_SYS_sched_setaffinity 122\n# define TAWC_SYS_kill              129\n# define TAWC_SYS_reboot            142",
    "TAWC_SYS_reboot            142",
)
replace_once(
    "include/sysnr.h",
    "# define TAWC_SYS_sched_setaffinity 203",
    "# define TAWC_SYS_sched_setaffinity 203\n# define TAWC_SYS_kill               62\n# define TAWC_SYS_reboot            169",
    "TAWC_SYS_reboot            169",
)
replace_once(
    "src/syscalls_control.c",
    "void tawcroot_control_register(void)\n{",
    "/* Droidmony-inspired: turn guest reboot(2) into exit codes 42 (restart)\n"
    " * and 43 (shutdown/poweroff/halt) so the host app cleanly stops or reboots\n"
    " * the container instead of treating guest power actions as a crash. */\n"
    "#define VOS_REBOOT_MAGIC1        0xfee1deadUL\n"
    "#define VOS_REBOOT_MAGIC2        672274793UL\n"
    "#define VOS_REBOOT_MAGIC2A       85072278UL\n"
    "#define VOS_REBOOT_MAGIC2B       369367448UL\n"
    "#define VOS_REBOOT_MAGIC2C       537993216UL\n"
    "#define VOS_REBOOT_CMD_RESTART   0x01234567U\n"
    "#define VOS_REBOOT_CMD_HALT      0xcdef0123U\n"
    "#define VOS_REBOOT_CMD_CAD_ON    0x89abcdefU\n"
    "#define VOS_REBOOT_CMD_CAD_OFF   0x00000000U\n"
    "#define VOS_REBOOT_CMD_POWER_OFF 0x4321fedcU\n"
    "#define VOS_REBOOT_CMD_RESTART2  0xa1b2c3d4U\n"
    "#define VOS_EXIT_REBOOT          42\n"
    "#define VOS_EXIT_SHUTDOWN        43\n\n"
    "static long handle_reboot(const tawcroot_syscall_args *args, ucontext_t *uc)\n"
    "{\n"
    "\t(void)uc;\n"
    "\tif (!(tawcroot_namespace.session & TAWC_NS_INIT_SESSION))\n"
    "\t\treturn TAWC_EPERM;\n"
    "\tif (tawcroot_identity_euid() != 0)\n"
    "\t\treturn TAWC_EPERM;\n"
    "\tunsigned long magic1 = (unsigned long)(uint32_t)args->a;\n"
    "\tunsigned long magic2 = (unsigned long)(uint32_t)args->b;\n"
    "\tunsigned int cmd = (unsigned int)args->c;\n"
    "\tif (magic1 != VOS_REBOOT_MAGIC1 ||\n"
    "\t    (magic2 != VOS_REBOOT_MAGIC2 && magic2 != VOS_REBOOT_MAGIC2A &&\n"
    "\t     magic2 != VOS_REBOOT_MAGIC2B && magic2 != VOS_REBOOT_MAGIC2C))\n"
    "\t\treturn TAWC_EINVAL;\n"
    "\tif (cmd == VOS_REBOOT_CMD_CAD_ON || cmd == VOS_REBOOT_CMD_CAD_OFF)\n"
    "\t\treturn 0;\n"
    "\tint exit_code = 0;\n"
    "\tif (cmd == VOS_REBOOT_CMD_POWER_OFF || cmd == VOS_REBOOT_CMD_HALT)\n"
    "\t\texit_code = VOS_EXIT_SHUTDOWN;\n"
    "\telse if (cmd == VOS_REBOOT_CMD_RESTART || cmd == VOS_REBOOT_CMD_RESTART2)\n"
    "\t\texit_code = VOS_EXIT_REBOOT;\n"
    "\telse\n"
    "\t\treturn TAWC_EINVAL;\n"
    "\tif (tawcroot_namespace.init_pid > 0) {\n"
    "\t\tlong me = TAWC_RAW(TAWC_SYS_getpid, 0, 0, 0, 0, 0, 0);\n"
    "\t\tif (me == (long)tawcroot_namespace.init_pid)\n"
    "\t\t\tTAWC_RAW(TAWC_SYS_exit_group, exit_code, 0, 0, 0, 0, 0);\n"
    "\t\tTAWCROOT_PATH_SCRATCH_AUTO(scratch);\n"
    "\t\ttawcroot_path_result r = tawcroot_path_translate(\"/dev/.vos_powerctl\", scratch->buf[0], 4096,\n"
    "\t\t\tTAWCROOT_PATH_PARENT_CREATE, TAWCROOT_PATH_INTENT_CREATE);\n"
    "\t\tif (!r.err) {\n"
    "\t\t\tconst char *leaf = *scratch->buf[0] ? scratch->buf[0] : \".vos_powerctl\";\n"
    "\t\t\tlong fd = tawc_openat(r.base_fd, leaf, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);\n"
    "\t\t\tif (fd >= 0) {\n"
    "\t\t\t\tconst char *msg = exit_code == VOS_EXIT_SHUTDOWN ? \"shutdown\\n\" : \"reboot\\n\";\n"
    "\t\t\t\t(void)tawc_write((int)fd, msg, exit_code == VOS_EXIT_SHUTDOWN ? 9 : 7);\n"
    "\t\t\t\ttawc_close((int)fd);\n"
    "\t\t\t}\n"
    "\t\t}\n"
    "\t\t(void)TAWC_RAW(TAWC_SYS_kill, (long)tawcroot_namespace.init_pid, 9 /* SIGKILL */, 0, 0, 0, 0);\n"
    "\t}\n"
    "\treturn 0;\n"
    "}\n\nvoid tawcroot_control_register(void)\n{",
    "handle_reboot(",
)
replace_once(
    "src/syscalls_control.c",
    "\ttawcroot_dispatch_install(TAWC_SYS_sched_setscheduler, handle_sched_setscheduler);\n}",
    "\ttawcroot_dispatch_install(TAWC_SYS_sched_setscheduler, handle_sched_setscheduler);\n\ttawcroot_dispatch_install(TAWC_SYS_reboot,             handle_reboot);\n}",
    "dispatch_install(TAWC_SYS_reboot",
)
